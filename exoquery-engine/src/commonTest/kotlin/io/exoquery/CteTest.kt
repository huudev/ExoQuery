package io.exoquery

import io.exoquery.lang.Token
import io.exoquery.lang.WithSqlQuery
import io.exoquery.xr.XR
import io.exoquery.xr.XRType
import io.exoquery.xr.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CteTest {
  private data class Person(val id: Int, val name: String)

  private val people = SqlQuery<Person>(XR.Entity("Person", XRType.Product.leaf("Person", "id", "name")))
  private val sqlite = SqliteDialect()

  @Test
  fun namedQueryPreservesShapeAndRoundTrips() {
    val table = people.asCte("select")
    val xr = unpackQuery(table.xr.packQuery())
    val (token, model) = sqlite.processQuery(xr)
    val with = assertIs<WithSqlQuery>(model)
    assertEquals(listOf("id", "name"), with.definitions.single().columns.map { it.name })
    assertEquals(people.xr.type, with.type)
    assertTrue(token.build().startsWith("WITH \"select\" (id, name) AS ("))
    assertTrue(token.build().contains(" FROM \"select\" "))
    val decoded = unpackQueryModel(model.encode())
    assertEquals(token.build(), with(sqlite) { decoded.token.build() })
  }

  @Test
  fun hoistsDefinitionsInDependencyOrderAndReusesTheSameReference() {
    val base = people.asCte("base")
    val derived = base.asCte("derived")
    val model = assertIs<WithSqlQuery>(sqlite.prepareQuery(XR.UnionAll(derived.xr, base.xr)))
    assertEquals(listOf("base", "derived"), model.definitions.map { it.name })
  }

  @Test
  fun detectsInvalidAndConflictingNames() {
    for (name in listOf("", "a.b", "1x", "name; DROP TABLE Person", "a b", "new\n"))
      assertFailsWith<IllegalArgumentException> { people.asCte(name) }
    val a = people.asCte("base")
    val b = people.asCte("BASE")
    assertFailsWith<IllegalArgumentException> { sqlite.prepareQuery(XR.Union(a.xr, b.xr)) }
    assertFailsWith<IllegalArgumentException> { sqlite.prepareQuery(people.asCte("person").xr) }
  }

  @Test
  fun checksNamesAfterCustomDialectRendering() {
    val custom = object : SqliteDialect() {
      override fun tokenizeTable(name: String, hasRename: XR.HasRename): Token =
        super.tokenizeTable(name.replace("_", ""), hasRename)
    }
    val a = people.asCte("adult_people")
    val b = people.asCte("adultPeople")
    assertFailsWith<IllegalArgumentException> { custom.prepareQuery(XR.UnionAll(a.xr, b.xr)) }
    assertFailsWith<IllegalArgumentException> { custom.prepareQuery(people.asCte("per_son").xr) }
  }

  @Test
  fun recursiveKeywordAndUnionAreDialectAware() {
    val tree = people.asRecursiveCte("tree", unionAll = false) { it }
    val sql = tree.buildRuntime(sqlite, null).value
    assertTrue(sql.startsWith("WITH RECURSIVE tree "))
    assertTrue(sql.contains(" UNION SELECT "))
    assertTrue(tree.buildRuntime(PostgresDialect(), null).value.startsWith("WITH RECURSIVE tree "))
    assertTrue(tree.buildRuntime(SqlServerDialect(), null).value.startsWith("WITH tree "))
  }

  @Test
  fun workingTableIsScopedToItsStep() {
    var leaked: SqlQuery<Person>? = null
    val noReference = people.asRecursiveCte("tree") { self ->
      leaked = SqlQuery(unpackQuery(self.xr.packQuery()))
      people
    }
    assertFailsWith<IllegalArgumentException> { noReference.buildRuntime(sqlite, null) }
    assertFailsWith<IllegalArgumentException> { leaked!!.buildRuntime(sqlite, null) }
    val repeated = people.asRecursiveCte("tree") { self -> SqlQuery(XR.UnionAll(self.xr, self.xr)) }
    assertFailsWith<IllegalArgumentException> { repeated.buildRuntime(sqlite, null) }
  }
}
