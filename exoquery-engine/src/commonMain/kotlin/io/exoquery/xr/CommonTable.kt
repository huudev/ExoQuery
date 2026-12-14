package io.exoquery.xr

import io.exoquery.BID
import io.exoquery.pprint.PPrinterConfig
import io.exoquery.pprint.Tree
import io.exoquery.printing.PrintSkipLoc
import kotlinx.serialization.Serializable

/**
 * A definition travels with the typed query through runtime splicing. Its [identity]
 * is independent of parameter IDs, which are rekeyed at each occurrence. A null
 * [source] is the recursive self-reference, never another copy of the definition.
 */
@Serializable
internal data class CommonTable(
  val name: String,
  val identity: BID,
  override val type: XRType,
  val source: XR.Query? = null,
  val recursive: Boolean = false
) : XR.CustomQuery {
  init {
    require(identifier.matches(name)) { "Invalid CTE name '$name': expected a simple SQL identifier" }
  }

  override val loc get() = source?.loc ?: XR.Location.Synth

  override fun handleStatelessTransform(transformer: StatelessTransformer) =
    if (source == null) this else copy(source = transformer(source))

  override fun <S> handleStatefulTransformer(transformer: StatefulTransformer<S>): Pair<CommonTable, StatefulTransformer<S>> {
    if (source == null) return this to transformer
    val (query, state) = transformer(source)
    return copy(source = query) to state
  }

  override fun showTree(config: PPrinterConfig): Tree =
    PrintSkipLoc<CommonTable>(serializer(), config).treeify(this, null, false, false)

  companion object {
    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
  }
}
