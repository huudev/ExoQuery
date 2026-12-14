package io.exoquery.jdbc.sqlite

import io.exoquery.SqliteDialect
import io.exoquery.asCte
import io.exoquery.asRecursiveCte
import io.exoquery.controller.jdbc.JdbcController
import io.exoquery.controller.jdbc.JdbcControllers
import io.exoquery.jdbc.runOn
import io.exoquery.sql
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import org.sqlite.SQLiteDataSource
import java.util.UUID

@Serializable
private data class CteNode(val id: Int, val parentId: Int, val label: String)

@Serializable
private data class CteSummary(val node: Int, val display: String)

// Keep one connection open so the runner's own connections can see the same
// in-memory database. No setup scripts or external database servers are needed.
private suspend fun withNodes(test: suspend (JdbcController) -> Unit) {
  val source = SQLiteDataSource().apply {
    url = "jdbc:sqlite:file:${UUID.randomUUID()}?mode=memory&cache=shared"
  }
  source.connection.use { connection ->
    connection.createStatement().use { statement ->
      statement.execute("CREATE TABLE CteNode(id INTEGER PRIMARY KEY, parentId INTEGER, label TEXT)")
      statement.execute(
        """INSERT INTO CteNode VALUES
          (1, 0, 'root'), (2, 1, 'branch'), (3, 1, 'leaf'), (4, 2, 'bud'), (5, 0, 'other')"""
      )
    }
    test(JdbcControllers.Sqlite(source))
  }
}

class CteSpec : FreeSpec({
  "dependent CTEs preserve projections and bind before the outer filter" {
    withNodes { ctx ->
      val parent = 1
      val excluded = 2
      val expected = "LEAF"
      val children = sql { Table<CteNode>().filter { it.parentId == param(parent) } }.asCte("children")
      val summaries = sql {
        children.filter { it.id != param(excluded) }.map { CteSummary(it.id, it.label.uppercase()) }
      }.asCte("summaries")
      val query = sql { summaries.filter { it.display == param(expected) } }
      val compiled = query.buildFor.Sqlite()
      compiled.value.trimStart().startsWith("WITH ") shouldBe true
      compiled.params.map { it.showValue() } shouldBe listOf("1", "2", "LEAF")
      compiled.runOn(ctx) shouldBe listOf(CteSummary(3, expected))
    }
  }

  "self-join uses two aliases but binds the definition only once" {
    withNodes { ctx ->
      val maxId = 3
      val nodes = sql { Table<CteNode>().filter { it.id <= param(maxId) } }.asCte("nodes")
      val query = sql.select {
        val parent = from(nodes)
        val child = join(nodes) { it.parentId == parent.id }
        parent.label to child.label
      }
      val compiled = query.build<SqliteDialect>()
      compiled.params.size shouldBe 1
      compiled.runOn(ctx).sortedBy { it.second } shouldBe listOf("root" to "branch", "root" to "leaf")
    }
  }

  "a scalar CTE composes with a second query" {
    withNodes { ctx ->
      val ids = sql { Table<CteNode>().map { it.id + 10 } }.asCte("shifted")
      val query = sql { ids.filter { it >= 14 }.sortedBy { it } }
      query.buildFor.Sqlite().runOn(ctx) shouldBe listOf(14, 15)
    }
  }

  "recursive UNION ALL binds the seed, step and body independently" {
    withNodes { ctx ->
      val rootId = 1
      val maxId = 4
      val omit = 3
      val seed = sql { Table<CteNode>().filter { it.id == param(rootId) } }
      val tree = seed.asRecursiveCte("tree") { parents ->
        sql.select {
          val parent = from(parents)
          val child = join(Table<CteNode>()) { it.parentId == parent.id }
          where { child.id <= param(maxId) }
          child
        }
      }
      val query = sql { tree.filter { it.id != param(omit) }.map { it.id }.sortedBy { it } }
      val compiled = query.buildFor.Sqlite()
      compiled.value.trimStart().startsWith("WITH RECURSIVE ") shouldBe true
      compiled.params.map { it.showValue() } shouldBe listOf("1", "4", "3")
      compiled.runOn(ctx) shouldBe listOf(1, 2, 4)
    }
  }

  "an EXISTS subquery can refer to an outer row and a named query" {
    withNodes { ctx ->
      val excluded = 3
      val nodes = sql { Table<CteNode>().filter { it.id != param(excluded) } }.asCte("candidate")
      val query = sql {
        Table<CteNode>().filter { p ->
          nodes.filter { it.parentId == p.id }.isNotEmpty()
        }.sortedBy { it.id }.map { it.id }
      }
      query.buildFor.Sqlite().runOn(ctx) shouldBe listOf(1, 2)
    }
  }

  "independent definitions from one capture keep their own bindings across UNION ALL" {
    withNodes { ctx ->
      fun childrenOf(id: Int) = sql { Table<CteNode>().filter { it.parentId == param(id) } }
      val first = childrenOf(1).asCte("first_parent")
      val second = childrenOf(2).asCte("second_parent")
      val compiled = sql { first unionAll second }.buildFor.Sqlite()
      compiled.params.map { it.showValue() } shouldBe listOf("1", "2")
      compiled.runOn(ctx).map { it.id }.sorted() shouldBe listOf(2, 3, 4)
    }
  }

  "recursive UNION deduplicates a shared ancestor" {
    withNodes { ctx ->
      val seed = sql { Table<CteNode>().filter { it.parentId == 1 } }
      val parents = seed.asRecursiveCte("parents", unionAll = false) { nodes ->
        sql.select {
          val child = from(nodes)
          val parent = join(Table<CteNode>()) { it.id == child.parentId }
          parent
        }
      }
      parents.buildFor.Sqlite().runOn(ctx).map { it.id }.sorted() shouldBe listOf(1, 2, 3)
    }
  }
})
