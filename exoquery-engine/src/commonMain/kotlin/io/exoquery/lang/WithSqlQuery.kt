package io.exoquery.lang

import io.exoquery.BID
import io.exoquery.xr.CommonTable
import io.exoquery.xr.StatelessTransformer
import io.exoquery.xr.XR
import io.exoquery.xr.XRType
import kotlinx.serialization.Serializable

/** WITH belongs to the whole statement, not any individual FROM or UNION arm. */
@Serializable
data class WithSqlQuery(
  val definitions: List<Definition>,
  val body: SqlQueryModel,
  override val type: XRType = body.type
) : SqlQueryModel {
  @Serializable
  data class Definition(
    val name: String,
    val columns: List<Column>,
    val query: SqlQueryModel,
    val recursive: Boolean
  )

  @Serializable
  data class Column(val name: String, val rename: XR.HasRename)

  fun transformQueries(f: (SqlQueryModel) -> SqlQueryModel) =
    copy(definitions = definitions.map { it.copy(query = f(it.query)) }, body = f(body))
}

/**
 * Hoist definitions after splicing but before normalization: otherwise ordinary
 * map/filter fusion could erase a CTE boundary. Visit dependencies first, then
 * lower every reference to an ordinary source so existing join/alias rules apply.
 */
internal class ExtractCommonTables(
  private val dialect: SqlIdiom,
  private val prepare: (XR.Query) -> SqlQueryModel
) : StatelessTransformer {
  private val definitions = mutableListOf<WithSqlQuery.Definition>()
  private val references = mutableMapOf<BID, XR.Query>()
  private val names = mutableSetOf<String>()
  private val physicalTables = mutableSetOf<String>()
  private var current: CommonTable? = null
  private var selfReferences = 0

  // Compare the names the database will see, including custom naming strategies.
  private fun Token.nameKey() = build().trim('"', '`', '[', ']').lowercase()

  fun apply(query: XR.Query): SqlQueryModel {
    val lowered = invoke(query)
    val shadowed = names.intersect(physicalTables)
    require(shadowed.isEmpty()) { "CTE name shadows a table in this query: $shadowed" }
    val body = prepare(lowered)
    return if (definitions.isEmpty()) body else WithSqlQuery(definitions.toList(), body)
  }

  override fun invoke(xr: XR.Entity): XR.Entity {
    physicalTables += dialect.tokenizeTable(xr.name, xr.hasRename).nameKey()
    return xr
  }

  override fun invoke(xr: XR.Query): XR.Query {
    val cte = (xr as? XR.CustomQueryRef)?.customQuery as? CommonTable ?: return super.invoke(xr)
    if (cte.source == null) {
      require(current?.identity == cte.identity) {
        "Recursive reference to '${cte.name}' is only valid in its own recursive step"
      }
      selfReferences++
      return references.getValue(cte.identity)
    }
    references[cte.identity]?.let { return it }
    require(names.add(dialect.tokenizeTable(cte.name).nameKey())) { "Duplicate CTE name '${cte.name}'" }

    val (columns, reference) = source(cte)
    references[cte.identity] = reference
    val parent = current
    val parentReferences = selfReferences
    current = cte
    selfReferences = 0
    val query = invoke(cte.source)
    require(!cte.recursive || selfReferences == 1) {
      "The recursive step of '${cte.name}' must reference its working table exactly once"
    }
    current = parent
    selfReferences = parentReferences
    definitions += WithSqlQuery.Definition(cte.name, columns, prepare(query), cte.recursive)
    return reference
  }

  // Explicit positional column lists make computed projections stable even
  // when RemoveExtraAlias drops aliases or UNION arms use different aliases.
  private fun source(cte: CommonTable): Pair<List<WithSqlQuery.Column>, XR.Query> {
    val columns = mutableListOf<WithSqlQuery.Column>()
    val fields = mutableListOf<Pair<String, XRType>>()
    fun flatten(type: XRType, path: List<String>, rename: XR.HasRename) {
      if (type is XRType.Product) {
        type.fields.forEach { (name, child) -> flatten(child, path + name, type.meta.fieldHasRename(name)) }
      } else {
        val name = if (path.isEmpty()) "value" else dialect.joinAlias(path)
        columns += WithSqlQuery.Column(name, rename)
        fields += name to type
      }
    }
    flatten(cte.type, emptyList(), XR.HasRename.NotHas)
    require(columns.isNotEmpty() && columns.distinctBy { dialect.tokenizeColumn(it.name, it.rename).nameKey() }.size == columns.size) {
      "CTE '${cte.name}' must have a nonempty list of distinct output columns"
    }
    // A flat row is already a valid table. For scalars and nested products,
    // project flattened columns back to the shape expected by Kotlin callers.
    if (cte.type is XRType.Product && cte.type.fields.none { it.second.isProduct() })
      return columns to XR.Entity(cte.name, cte.type)

    val row = XRType.Product(cte.name, fields)
    val alias = XR.Ident("cteRow", row)
    val flat = columns.iterator()
    fun project(type: XRType): XR.Expression =
      if (type is XRType.Product)
        XR.Product(type.name, type.fields.map { (field, child) -> field to project(child) })
      else
        flat.next().let { XR.Property(alias, it.name, it.rename) }

    return columns to XR.Map(XR.Entity(cte.name, row), alias, project(cte.type))
  }
}
