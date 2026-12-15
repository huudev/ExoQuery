# Typed common table expressions

This fork adds **SELECT** CTEs to the multiplatform engine. The functions return
`SqlQuery<T>`, not SQL strings. Define them **outside** a capture, then pass the
result to ordinary `sql { ... }` or `sql.select { ... }` blocks. No new runner,
JDBC dependency or bundled SQLite engine is required by this API.

## Try the fork locally

Use the Kotlin and ExoQuery plugin versions matching this checkout (Kotlin
`2.3.0`, plugin `2.3.0-2.0.4.PL`). The published upstream engine does **not**
contain these extensions. With the fork checked out next to an existing
ExoQuery application, add this to the application's `settings.gradle.kts`
(adjust the relative path if needed):

```kotlin
includeBuild("../ExoQuery/exoquery-engine")
```

The included build substitutes the local engine for the plugin's
`io.exoquery:exoquery-engine` dependency. Keep the rest of the checkout, including
`build-logic` and the version catalog. Check the resolved dependency graph if
another build already substitutes the same module.

## Reuse, chain and join

```kotlin
import io.exoquery.*
import kotlinx.serialization.Serializable

@Serializable
data class Node(val id: Int, val parentId: Int, val label: String)

@Serializable
data class Summary(val node: Int, val display: String)

fun childrenOf(parentId: Int, excludedId: Int): SqlQuery<Summary> {
  val children = sql {
    Table<Node>().filter { it.parentId == param(parentId) }
  }.asCte("children")
  val summaries = sql {
    children.filter { it.id != param(excludedId) }
      .map { Summary(it.id, it.label.uppercase()) }
  }.asCte("summaries")
  return sql { summaries.sortedBy { it.node } }
}
```

### Generated SQLite SQL: chained CTEs

Build with `childrenOf(1, 2).buildFor.Sqlite()`. Inspect the SQL with
`println(childrenOf(1, 2).buildFor.Sqlite().value)` or execute it with the
existing runner's `runOn(controller)`. The SQL is assembled at runtime:

```sql
WITH children (id, parentId, label) AS (
  SELECT it.id, it.parentId, it.label
  FROM Node it
  WHERE it.parentId = ?
), summaries (node, display) AS (
  SELECT it.id AS node, UPPER(it.label) AS display
  FROM children it
  WHERE it.id <> ?
)
SELECT it.node, it.display
FROM summaries it
ORDER BY it.node ASC
```

The bound values are `[1, 2]`, in placeholder order: `parentId` first,
then `excludedId`. `summaries` reads from `children`, so it is declared
after it in the same `WITH`. Kotlin's `uppercase()` becomes SQL `UPPER(...)`,
and the projection supplies the `node` and `display` columns of `Summary`.

### Reuse in a self-join

Reuse the **same** value to emit only one definition and one set of bindings:

```kotlin
val nodes = sql { Table<Node>().filter { it.id <= 100 } }.asCte("nodes")
val pairs = sql.select {
  val parent = from(nodes)
  val child = join(nodes) { it.parentId == parent.id }
  parent.label to child.label
}
```

### Generated SQLite SQL: reuse in a self-join

`pairs.buildFor.Sqlite().value` produces the following SQL (formatted for
readability):

```sql
WITH nodes (id, parentId, label) AS (
  SELECT it.id, it.parentId, it.label
  FROM Node it
  WHERE it.id <= 100
)
SELECT parent.label AS first, child.label AS second
FROM nodes parent
INNER JOIN nodes child ON child.parentId = parent.id
```

Both sides of the join refer to the same Kotlin `nodes` value. The SQL defines
`nodes` once and reads it under two aliases. The literal `100` is part of the SQL,
so this example has no bound parameters. `first` and `second` are the columns
of the result pair.

A single statement-level `WITH` contains reachable definitions in dependency
order. The usual parameter tokens are retained in SQL order. Computed and
nested projections have explicit positional column lists; scalar rows use a
single `value` column. Two independent definitions cannot use the same name.
Use simple identifiers (`[A-Za-z_][A-Za-z0-9_]*`) that do not shadow source
tables. Prefer non-keywords for portability.

## Recursion

```kotlin
fun descendants(rootId: Int): SqlQuery<Node> {
  val seed = sql { Table<Node>().filter { it.id == param(rootId) } }
  return seed.asRecursiveCte("tree", unionAll = false) { parents ->
    sql.select {
      val parent = from(parents)
      val child = join(Table<Node>()) { it.parentId == parent.id }
      child
    }
  }
}
```

This includes the root. `unionAll = false` uses `UNION` to deduplicate **entire
rows** on SQLite. The default `UNION ALL` retains duplicates: use it only with a
terminating step (e.g. an acyclic tree or an explicit depth bound). Reference
the working table exactly once in the recursive term's FROM/JOIN and return
the same Kotlin row type as the seed. Never store the working table for use
outside that step.

### Generated SQLite SQL: recursion

`descendants(1).buildFor.Sqlite().value` produces:

```sql
WITH RECURSIVE tree (id, parentId, label) AS (
  SELECT it.id, it.parentId, it.label
  FROM Node it
  WHERE it.id = ?
  UNION
  SELECT child.id, child.parentId, child.label
  FROM tree parent
  INNER JOIN Node child ON child.parentId = parent.id
)
SELECT x.id, x.parentId, x.label
FROM tree x
```

The bound value is `[1]`. The first SELECT seeds the CTE with the root;
the second SELECT reads the working table and finds the next set of children.
The final SELECT includes the root and its descendants. It does not guarantee
row order; add a sort to the outer query if the caller needs one.

## Scope and verification

- Kotlin checks row types. The final SQL is assembled at runtime by the normal
  dynamic-query path. The compiler may warn that a query could not be transformed
  at compile time. This is not a static Room `@Query` generator.
- This is for SELECT statements. Data-modifying CTEs, materialization hints,
  mutual recursion and correlated CTE definitions are not part of this API.
  An outer query can still use a CTE inside a correlated `EXISTS`.
- SQLite is the integration target. On Android the connected SQLite engine must
  support the query (CTEs require SQLite 3.8.3 or newer). The in-memory JDBC
  tests do not replace Android device tests. Other dialects have their own
  restrictions on recursive syntax, sorting, limits, aggregates and unions.
- From the fork root with JDK 17 and the upstream build prerequisites:

```sh
./gradlew -p exoquery-engine jvmTest --tests io.exoquery.CteTest
./gradlew :exoquery-runner-jdbc:jvmTest --tests io.exoquery.jdbc.sqlite.CteSpec
```

See the [engine tests](../exoquery-engine/src/commonTest/kotlin/io/exoquery/CteTest.kt)
and [SQLite execution tests](../exoquery-runner-jdbc/src/test/kotlin/io/exoquery/jdbc/sqlite/CteSpec.kt).
