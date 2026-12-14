package io.exoquery

import io.exoquery.xr.CommonTable
import io.exoquery.xr.XR

/**
 * Name a query for reuse in a single WITH statement. Call this *outside* a sql block,
 * then use the result like any other SqlQuery, including in from(), join() and subqueries.
 * A definition is emitted once, no matter how often that same query is referenced.
 *
 *     val adults = sql { Table<Person>().filter { it.age >= 18 } }.asCte("adults")
 *     val names = sql { adults.map { it.name } }
 *
 * Names must be simple SQL identifiers, unique (ignoring case) within the statement.
 * The usual ExoQuery build functions compile a query containing a CTE at runtime.
 */
fun <T> SqlQuery<T>.asCte(name: String): SqlQuery<T> {
  val table = CommonTable(name, BID.new(), xr.type, xr)
  return SqlQuery(XR.CustomQueryRef(table), runtimes, params)
}

/**
 * Create a recursive CTE whose non-recursive term is this query. The [step] receives
 * a typed reference to the current working table and must return the same row type.
 * Use that reference only inside the step. Specify a termination condition in the step.
 * [unionAll] defaults to UNION ALL; false selects UNION (duplicate elimination).
 *
 *     val tree = roots.asRecursiveCte("tree") { parents ->
 *       sql.select {
 *         val p = from(parents)
 *         val child = join(Table<Node>()) { it.parentId == p.id }
 *         child
 *       }
 *     }
 */
fun <T> SqlQuery<T>.asRecursiveCte(
  name: String,
  unionAll: Boolean = true,
  step: (SqlQuery<T>) -> SqlQuery<T>
): SqlQuery<T> {
  val self = CommonTable(name, BID.new(), xr.type, source = null, recursive = true)
  val next = step(SqlQuery(XR.CustomQueryRef(self)))
  // Keep both quotations independent: the same captured function can provide
  // both terms, with identical compile-time bind IDs but different values.
  val seedTag = XR.TagForSqlQuery(BID.new(), xr.type)
  val stepTag = XR.TagForSqlQuery(BID.new(), next.xr.type)
  val terms = if (unionAll) XR.UnionAll(seedTag, stepTag) else XR.Union(seedTag, stepTag)
  return SqlQuery(
    XR.CustomQueryRef(self.copy(source = terms)),
    RuntimeSet.of(seedTag.id to this, stepTag.id to next)
  )
}
