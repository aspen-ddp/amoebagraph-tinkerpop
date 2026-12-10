package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.IdCodec
import org.apache.tinkerpop.gremlin.structure.Graph.Features
import org.apache.tinkerpop.gremlin.structure.Graph.Features.{DataTypeFeatures, EdgeFeatures, EdgePropertyFeatures, GraphFeatures, VariableFeatures, VertexFeatures, VertexPropertyFeatures}
import org.apache.tinkerpop.gremlin.structure.VertexProperty
import org.apache.tinkerpop.gremlin.structure.util.StringFactory

/** What the provider supports, declared exactly: unsupported features are off, never emulated (docs/Design.md,
  * "Features")
  */
object AmoebaFeatures extends Features:

  /** The value types `ValueCodec` encodes: no arrays other than byte[], no serializable objects */
  private trait Values extends DataTypeFeatures:
    override def supportsBooleanArrayValues(): Boolean = false
    override def supportsDoubleArrayValues(): Boolean = false
    override def supportsFloatArrayValues(): Boolean = false
    override def supportsIntegerArrayValues(): Boolean = false
    override def supportsStringArrayValues(): Boolean = false
    override def supportsLongArrayValues(): Boolean = false
    override def supportsSerializableValues(): Boolean = false

  /** Long, String and UUID ids (any integral number as a long), user-supplied or generated */
  private trait Ids extends Features.ElementFeatures:
    override def supportsNullPropertyValues(): Boolean = false
    override def supportsCustomIds(): Boolean = false
    override def supportsAnyIds(): Boolean = false
    override def willAllowId(id: AnyRef): Boolean = IdCodec.isSupported(id)

  private object VertexPropertyValues extends VertexPropertyFeatures with Values:
    override def supportsNullPropertyValues(): Boolean = false
    // A vertex property's id is derived from its vertex's and its key: none is supplied
    override def supportsUserSuppliedIds(): Boolean = false
    override def supportsNumericIds(): Boolean = false
    override def supportsStringIds(): Boolean = false
    override def supportsUuidIds(): Boolean = false
    override def supportsCustomIds(): Boolean = false
    override def supportsAnyIds(): Boolean = false
    override def willAllowId(id: AnyRef): Boolean = false

  private object EdgePropertyValues extends EdgePropertyFeatures with Values

  private object NoVariables extends VariableFeatures:
    override def supportsVariables(): Boolean = false
    override def supportsBooleanValues(): Boolean = false
    override def supportsByteValues(): Boolean = false
    override def supportsDoubleValues(): Boolean = false
    override def supportsFloatValues(): Boolean = false
    override def supportsIntegerValues(): Boolean = false
    override def supportsLongValues(): Boolean = false
    override def supportsMapValues(): Boolean = false
    override def supportsMixedListValues(): Boolean = false
    override def supportsBooleanArrayValues(): Boolean = false
    override def supportsByteArrayValues(): Boolean = false
    override def supportsDoubleArrayValues(): Boolean = false
    override def supportsFloatArrayValues(): Boolean = false
    override def supportsIntegerArrayValues(): Boolean = false
    override def supportsStringArrayValues(): Boolean = false
    override def supportsLongArrayValues(): Boolean = false
    override def supportsSerializableValues(): Boolean = false
    override def supportsStringValues(): Boolean = false
    override def supportsUniformListValues(): Boolean = false

  private object GraphSet extends GraphFeatures:
    override def supportsComputer(): Boolean = false
    // Several graph instances over one database, in one process or many, as AmoebaGraph supports
    override def supportsConcurrentAccess(): Boolean = true
    override def supportsThreadedTransactions(): Boolean = false
    override def variables(): VariableFeatures = NoVariables

  private object VertexSet extends VertexFeatures with Ids:
    override def getCardinality(key: String): VertexProperty.Cardinality = VertexProperty.Cardinality.single
    override def supportsMultiProperties(): Boolean = false
    override def supportsMetaProperties(): Boolean = false
    override def properties(): VertexPropertyFeatures = VertexPropertyValues

  private object EdgeSet extends EdgeFeatures with Ids:
    override def properties(): EdgePropertyFeatures = EdgePropertyValues

  override def graph(): GraphFeatures = GraphSet
  override def vertex(): VertexFeatures = VertexSet
  override def edge(): EdgeFeatures = EdgeSet

  override def toString: String = StringFactory.featureString(this)
