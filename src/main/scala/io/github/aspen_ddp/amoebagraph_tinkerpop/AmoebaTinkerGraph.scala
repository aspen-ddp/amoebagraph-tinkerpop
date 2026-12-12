package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.{GraphDatabase, GraphTransaction, IndexState, IndexedElement, PropertyIndex}
import io.github.aspen_ddp.amoebagraph.error.{IndexNotFound, IndexNotReady, IndexedValueTooLarge, NoSuchDatabase,
  IdTooLarge, LabelTooLarge, PropertyKeyTooLarge, PropertyValueTooLarge}
import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.{IdCodec, ValueCodec}
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.{Blocking, WalkIterator}
import io.github.aspen_ddp.amoebagraph_tinkerpop.service.IndexServices
import io.github.aspen_ddp.amoebagraph_tinkerpop.strategy.{AmoebaGraphStepStrategy, IndexPlan, Probe, ProbePart}
import io.github.aspen_ddp.aspen.cmdline.ClientSession
import org.apache.commons.configuration2.{BaseConfiguration, Configuration}
import org.apache.tinkerpop.gremlin.process.computer.GraphComputer
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies
import org.apache.tinkerpop.gremlin.structure.service.ServiceRegistry
import org.apache.tinkerpop.gremlin.structure.{Edge, Element, Graph, Transaction, Vertex}
import org.apache.tinkerpop.gremlin.structure.util.{CloseableIterator, ElementHelper, StringFactory}

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** A TinkerPop graph over an AmoebaGraph database.
  *
  * Vertices and edges are light handles bound to the graph, not to a transaction: every read and write through them
  * goes through the calling thread's transaction (`tx()`), opened on first use. Calls block on AmoebaGraph's futures,
  * so they must never be made on the Aspen client's own execution context (docs/Design.md, "Elements and
  * transactions").
  */
@Graph.OptIn(Graph.OptIn.SUITE_STRUCTURE_STANDARD)
// Each opt-out is listed, with its reason, in docs/Design.md, "Conformance"
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingStringRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingStringRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingFloatRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingFloatRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingDoubleRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithNumericIdSupportUsingDoubleRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithUuidIdSupportUsingStringRepresentation",
  reason = AmoebaTinkerGraph.UuidIdByString)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateVerticesWithUuidIdSupportUsingStringRepresentations",
  reason = AmoebaTinkerGraph.UuidIdByString)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingStringRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingStringRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingFloatRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingFloatRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingDoubleRepresentation",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithNumericIdSupportUsingDoubleRepresentations",
  reason = AmoebaTinkerGraph.NumericIdByOtherForm)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithUuidIdSupportUsingStringRepresentation",
  reason = AmoebaTinkerGraph.UuidIdByString)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.GraphTest",
  method = "shouldIterateEdgesWithUuidIdSupportUsingStringRepresentations",
  reason = AmoebaTinkerGraph.UuidIdByString)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteEdge", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteEdge", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteDetachedEdge", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteDetachedEdge", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteDetachedEdgeAsReference", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoEdgeTest",
  method = "shouldReadWriteDetachedEdgeAsReference", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexNoEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexNoEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteDetachedVertexNoEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteDetachedVertexNoEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteDetachedVertexAsReferenceNoEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteDetachedVertexAsReferenceNoEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithOUTEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithOUTEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithINEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithINEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithBOTHEdges", specific = "graphson-v1",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoVertexTest",
  method = "shouldReadWriteVertexWithBOTHEdges", specific = "graphson-v2",
  reason = AmoebaTinkerGraph.UntypedGraphSONIds)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldReadWriteModern", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldReadWriteModernToFileWithHelpers", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldReadWriteClassic", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldReadWriteClassicToFileWithHelpers", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldMigrateModernGraph", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
@Graph.OptOut(test = "org.apache.tinkerpop.gremlin.structure.io.IoGraphTest",
  method = "shouldMigrateClassicGraph", specific = "gryo-v3",
  reason = AmoebaTinkerGraph.IntegerIdsAsLong)
final class AmoebaTinkerGraph private (val db: GraphDatabase, conf: Configuration, onClose: () => Unit) extends Graph:

  private val transaction = new AmoebaTransaction(this)

  /** This thread's transaction, opening it (TinkerPop's read-write behaviour) */
  private[amoebagraph_tinkerpop] def gtx: GraphTransaction = transaction.gtx

  /** Marks this thread's transaction as writing, so its commit commits */
  private[amoebagraph_tinkerpop] def wrote(): Unit = transaction.wrote()

  /** The index definitions a graph step plans by: the database's listing. A seam for tests, to fail the read */
  @volatile private[amoebagraph_tinkerpop] var planningIndexes: () => Future[Vector[PropertyIndex]] =
    () => db.listIndexes()

  /** The vertices with any of the labels, by AmoebaGraph's label trees, one label after another */
  private[amoebagraph_tinkerpop] def verticesWithLabels(labels: Set[String]): CloseableIterator[Vertex] =
    val t = gtx
    WalkIterator[Vertex]: fn =>
      labels.toList.foldLeft(Future.unit): (walked, label) =>
        walked.flatMap(_ => labelWalk(t, IndexedElement.Vertex, label)(v => fn(v.asInstanceOf[Vertex])))(
          using ExecutionContext.parasitic)

  /** The walk of `label`'s vertices or edges in `t` */
  private def labelWalk(t: GraphTransaction, element: IndexedElement, label: String)
                       (fn: Element => Future[Unit]): Future[Unit] =
    element match
      case IndexedElement.Vertex => t.foreachVertexWithLabel(label)(v => fn(AmoebaVertex(this, v.id, v.label)))
      case IndexedElement.Edge   => t.foreachEdgeWithLabel(label)(e => fn(AmoebaEdge(this, e)))

  /** The lookup of one probe part in `t`'s index of `label`'s vertices or edges on `key` */
  private def lookup(t: GraphTransaction, element: IndexedElement, label: String, key: String, part: ProbePart)
                    (fn: Element => Future[Unit]): Future[Unit] =
    IndexPlan.lookups.incrementAndGet()
    (element, part) match
      case (IndexedElement.Vertex, ProbePart.Exact(value)) =>
        t.foreachVertexWithValue(label, key, value)(v => fn(AmoebaVertex(this, v.id, v.label)))
      case (IndexedElement.Vertex, ProbePart.Range(from, to)) =>
        t.foreachVertexInRange(label, key, from, to)(v => fn(AmoebaVertex(this, v.id, v.label)))
      case (IndexedElement.Edge, ProbePart.Exact(value)) =>
        t.foreachEdgeWithValue(label, key, value)(e => fn(AmoebaEdge(this, e)))
      case (IndexedElement.Edge, ProbePart.Range(from, to)) =>
        t.foreachEdgeInRange(label, key, from, to)(e => fn(AmoebaEdge(this, e)))

  /** The labels of the vertices or edges, in UTF-8 byte order, including the open transaction's own writes. Awaits the
    * listing, so not for the Aspen client's context
    */
  private[amoebagraph_tinkerpop] def labels(element: IndexedElement): Vector[String] =
    val t = gtx
    val found = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val fn: String => Future[Unit] = label =>
      found.add(label)
      Future.unit
    Blocking.await(element match
      case IndexedElement.Vertex => t.foreachVertexLabel(fn)
      case IndexedElement.Edge   => t.foreachEdgeLabel(fn))
    found.asScala.toVector

  /** The vertices or edges of the labels, one label after another, each from its chosen index (`IndexPlan.choose`)
    * or by its walk; with the plan's profile text. A label's lookups failing `IndexNotFound`, `IndexNotReady` or
    * `IndexedValueTooLarge` before they yielded anything are replaced by its walk; an index gone after they yielded
    * fails the walk with an `IllegalStateException` naming it, as the walk would repeat elements; a lookup failing
    * `IndexedValueTooLarge` after it yielded fails with that error, which the commit would also fail with. A probe of
    * no parts yields nothing for its label. A probe of several parts yields each element once, though the consumer
    * moves it from one part to a later one between them
    */
  private[amoebagraph_tinkerpop] def planned[E <: Element](element: IndexedElement, labels: Vector[String],
      probes: Vector[Probe], ready: Vector[PropertyIndex],
      onFallback: String => Unit = _ => ()): (CloseableIterator[E], String) =
    val t = gtx
    val plans = labels.map(label => label -> IndexPlan.choose(probes, ready, element, label).map(_._1))
    val fellBack = new java.util.concurrent.atomic.AtomicReference[Set[String]](Set.empty)
    def render(fell: Set[String]): String =
      plans.map:
        case (label, Some(p)) =>
          val fallen = if fell.contains(label) then ", fell back to label walk" else ""
          s"$label: index ${p.key} (${IndexPlan.kindName(p.kind)}, ${p.parts.size} parts)$fallen"
        case (label, None)    => s"$label: label walk"
      .mkString("; ")
    val text = render(Set.empty)
    given ExecutionContext = ExecutionContext.parasitic
    def indexed(label: String, probe: Probe, fn: Element => Future[Unit]): Future[Unit] =
      // Set before the element is handed over; read once the label's lookups have failed
      val yielded = new java.util.concurrent.atomic.AtomicBoolean(false)
      // Each part's lookup re-expands the transaction's writes, so an element a consumer moved from an earlier part
      // into a later one is found again: with several parts, the ids handed over, to skip repeats. An element has one
      // label, so other labels cannot repeat it
      val seen =
        if probe.parts.size > 1 then
          Some(java.util.concurrent.ConcurrentHashMap.newKeySet[AnyRef]())
        else
          None
      val handing: Element => Future[Unit] = e =>
        if seen.forall(_.add(e.id())) then
          yielded.set(true)
          fn(e)
        else
          Future.unit
      probe.parts.foldLeft(Future.unit): (looked, part) =>
        looked.flatMap: _ =>
          try lookup(t, element, label, probe.key, part)(handing)
          catch case scala.util.control.NonFatal(e) => Future.failed(e)
      .recoverWith:
        case _: (IndexNotFound | IndexNotReady | IndexedValueTooLarge) if !yielded.get =>
          // Runs on the Aspen client's context, before the walk yields anything: the consumer sees it with the elements
          onFallback(render(fellBack.updateAndGet(_ + label)))
          labelWalk(t, element, label)(fn)
        case e: (IndexNotFound | IndexNotReady) =>
          Future.failed(new IllegalStateException(s"The index on $label.${probe.key} was dropped during a lookup", e))
    val walk = WalkIterator[Element]: fn =>
      plans.foldLeft(Future.unit): (walked, plan) =>
        walked.flatMap: _ =>
          plan match
            case (label, Some(probe)) => indexed(label, probe, fn)
            case (label, None)        => labelWalk(t, element, label)(fn)
    (walk.asInstanceOf[CloseableIterator[E]], text)

  /** Refuses, as an `IllegalArgumentException`, an encoded value over the database's indexed value limit when a
    * `Building` or `Ready` index of `element` covers (label, key). Values within the limit cost no read; the index
    * listing is awaited, so not for the Aspen client's context
    */
  private[amoebagraph_tinkerpop] def checkIndexedSize(element: IndexedElement, label: String, key: String,
      encoded: com.google.protobuf.ByteString): Unit =
    if encoded.size() > db.config.indexedValueLimit then
      val covered = Blocking.await(db.listIndexes()).exists: i =>
        i.element == element && i.label == label && i.key == key &&
          (i.state == IndexState.Building || i.state == IndexState.Ready)
      if covered then
        throw new IllegalArgumentException(
          s"The value of $label.$key is ${encoded.size()} bytes encoded, over the indexed value limit of " +
          s"${db.config.indexedValueLimit}: the key is indexed")

  override def addVertex(keyValues: AnyRef*): Vertex =
    ElementHelper.legalPropertyKeyValueArray(keyValues*)
    val t = gtx
    val suppliedId = ElementHelper.getIdValue(keyValues*)
    val gid =
      if suppliedId.isPresent then
        val id = IdCodec.toGraphId(suppliedId.get).getOrElse(
          throw Vertex.Exceptions.userSuppliedIdsOfThisTypeNotSupported())
        // AmoebaGraph would fail only the commit (IdAlreadyInUse): read first, as TinkerPop expects
        if Blocking.await(t.getVertex(id)).isDefined then
          throw Graph.Exceptions.vertexWithIdAlreadyExists(suppliedId.get)
        id
      else
        IdCodec.generate()
    val label = ElementHelper.getLabelValue(keyValues*).orElse(Vertex.DEFAULT_LABEL)
    ElementHelper.validateLabel(label)
    val properties = AmoebaTinkerGraph.properties(keyValues)
    properties.foreach((key, encoded) => checkIndexedSize(IndexedElement.Vertex, label, key, encoded))
    AmoebaTinkerGraph.sized(t.addVertex(gid, label, properties))
    wrote()
    AmoebaVertex(this, gid, label)

  /** No ids: every vertex, by a walk. Ids (values or vertices): each that exists, in order; absent ones and ids of
    * unsupported types are skipped
    */
  override def vertices(vertexIds: AnyRef*): java.util.Iterator[Vertex] =
    val t = gtx
    if vertexIds == null || vertexIds.isEmpty then
      WalkIterator[Vertex](fn => t.foreachVertex(v => fn(AmoebaVertex(this, v.id, v.label))))
    else
      AmoebaTinkerGraph.checkIdArgs(vertexIds)
      val found = vertexIds.flatMap(IdCodec.toGraphId).flatMap: gid =>
        Blocking.await(t.getVertex(gid)).map(v => AmoebaVertex(this, v.id, v.label): Vertex)
      WalkIterator.ofSeq(found)

  /** The edges with any of the labels, by AmoebaGraph's label trees, one label after another */
  private[amoebagraph_tinkerpop] def edgesWithLabels(labels: Set[String]): CloseableIterator[Edge] =
    val t = gtx
    WalkIterator[Edge]: fn =>
      labels.toList.foldLeft(Future.unit): (walked, label) =>
        walked.flatMap(_ => labelWalk(t, IndexedElement.Edge, label)(e => fn(e.asInstanceOf[Edge])))(
          using ExecutionContext.parasitic)

  /** As `vertices`: no ids, every edge; ids (values or edges), each that exists, in order */
  override def edges(edgeIds: AnyRef*): java.util.Iterator[Edge] =
    val t = gtx
    if edgeIds == null || edgeIds.isEmpty then
      WalkIterator[Edge](fn => t.foreachEdge(e => fn(AmoebaEdge(this, e))))
    else
      AmoebaTinkerGraph.checkIdArgs(edgeIds)
      val found = edgeIds.flatMap(IdCodec.toGraphId).flatMap: gid =>
        Blocking.await(t.getEdge(gid)).map(e => AmoebaEdge(this, e): Edge)
      WalkIterator.ofSeq(found)

  override def tx(): Transaction = transaction

  override def compute[C <: GraphComputer](graphComputerClass: Class[C]): C =
    throw Graph.Exceptions.graphComputerNotSupported()

  override def compute(): GraphComputer = throw Graph.Exceptions.graphComputerNotSupported()

  override def variables(): Graph.Variables = throw Graph.Exceptions.variablesNotSupported()

  override def configuration(): Configuration = conf

  override def features(): Graph.Features = AmoebaFeatures

  /** The `g.call()` services: `amoeba.index.declare`, `amoeba.index.drop` and `amoeba.index.list` */
  private lazy val services: ServiceRegistry = IndexServices.registry(this)

  override def getServiceRegistry: ServiceRegistry = services

  /** Rolls back this thread's transaction and runs the opener's `onClose`. Nothing durable is shut down (crash-only),
    * and other threads' transactions are left as they are
    */
  override def close(): Unit =
    if transaction.isOpen then
      transaction.rollback()
    onClose()

  override def toString: String = StringFactory.graphString(this, s"amoebagraph ${db.uuid}")

object AmoebaTinkerGraph:
  // Reasons of the conformance opt-outs (docs/Design.md, "Conformance"). Each needs a design decision: TinkerPop's
  // tests expect ids found by another form of themselves, where the provider keeps an id's type (Identifiers)
  final val NumericIdByOtherForm =
    "needs design decision: a numeric id is not found by its string or floating point form (an id keeps its type)"
  final val UuidIdByString = "needs design decision: a UUID id is not found by its string form (an id keeps its type)"
  final val UntypedGraphSONIds =
    "needs design decision: the test looks an element up by id().toString(); a UUID id is not found by its string form"
  final val IntegerIdsAsLong =
    "needs design decision: integral ids are stored as Long, so the toy graphs' Integer ids read back as Long"

  // The provider's traversal strategies, TinkerPop's defaults and AmoebaGraphStepStrategy (label walks for hasLabel),
  // registered once the companion loads, which every graph's construction does (the constructor is private)
  TraversalStrategies.GlobalCache.registerStrategies(classOf[AmoebaTinkerGraph],
    TraversalStrategies.GlobalCache.getStrategies(classOf[Graph]).clone()
      .addStrategies(AmoebaGraphStepStrategy.instance()))

  /** A graph over a database the application has loaded, with its own Aspen client. Closing it closes nothing else */
  def open(db: GraphDatabase): AmoebaTinkerGraph =
    val conf = new BaseConfiguration()
    conf.setProperty(Graph.GRAPH, classOf[AmoebaTinkerGraph].getName)
    conf.setProperty(DatabaseUuidKey, db.uuid.toString)
    new AmoebaTinkerGraph(db, conf, () => ())

  /** As `open(db)`, the graph's `configuration()` being `conf`, as given: for a factory of the application's own that
    * `GraphFactory.open` reaches (its `gremlin.graph`) and that loads the database itself
    */
  def open(db: GraphDatabase, conf: Configuration): AmoebaTinkerGraph =
    new AmoebaTinkerGraph(db, conf, () => ())

  /** Path of the Aspen client configuration file (required) */
  val ClientConfigKey = "amoebagraph.client-config"
  /** Name of the AmoebaGraph database (required) */
  val DatabaseKey = "amoebagraph.database"
  /** Directory for the Aspen network's cache (optional) */
  val NetworkCacheDirKey = "amoebagraph.network-cache-dir"
  /** Informational: the UUID of the database of a graph made by `open(db)` */
  val DatabaseUuidKey = "amoebagraph.database-uuid"

  /** TinkerPop's `GraphFactory.open` calls this (a static forwarder): a graph over the named database, with an
    * Aspen client of its own, which `close()` shuts down. A missing key fails before any I/O
    */
  def open(conf: Configuration): AmoebaTinkerGraph =
    def required(key: String): String =
      Option(conf.getString(key, null)).filter(_.nonEmpty).getOrElse:
        throw new IllegalArgumentException(s"Missing required configuration key '$key'")
    val clientConfig = required(ClientConfigKey)
    val name = required(DatabaseKey)
    val cacheDir = Option(conf.getString(NetworkCacheDirKey, null)).filter(_.nonEmpty).map(os.Path(_, os.pwd))

    val session = ClientSession.open(os.Path(clientConfig, os.pwd), None)
    // A failure inside createAspenClient leaves nothing here to shut down: what it made is Aspen's
    val (client, network, _) = ClientSession.createAspenClient(session, cacheDir, GraphDatabase.typeFactories)
    def shutdown(): Unit =
      client.shutdown()
      network.shutdown(1.second)
    try
      network.startIoThread(client)
      val db =
        try Blocking.await(GraphDatabase.load(client, name))
        catch
          case e: NoSuchDatabase => throw new IllegalArgumentException(s"No AmoebaGraph database named '$name'", e)
      new AmoebaTinkerGraph(db, conf, () => shutdown())
    catch
      case e: Throwable =>
        shutdown()
        throw e

  /** TinkerPop 3.8.2 has no `Graph.Exceptions.idArgsMustBeEitherIdOrElement`: an `IllegalArgumentException` as
    * earlier versions threw
    */
  def idArgsMustBeEitherIdOrElement(): IllegalArgumentException =
    new IllegalArgumentException("Provided ids must be either all ids or all elements, not a mixture of both")

  /** TinkerPop 3.8.2 has no `Graph.Exceptions.elementNotFound`: a `NoSuchElementException` with the message earlier
    * versions had
    */
  def vertexNotFound(id: AnyRef): java.util.NoSuchElementException =
    new java.util.NoSuchElementException(
      s"The Vertex with id $id of type ${id.getClass.getSimpleName} does not exist in the graph")

  /** Ids are all elements or all plain ids, as TinkerPop expects */
  private[amoebagraph_tinkerpop] def checkIdArgs(ids: Seq[AnyRef]): Unit =
    if ids.exists(_.isInstanceOf[Element]) && !ids.forall(_.isInstanceOf[Element]) then
      throw AmoebaTinkerGraph.idArgsMustBeEitherIdOrElement()

  /** AmoebaGraph's size errors as TinkerPop's for an illegal argument, with AmoebaGraph's message and error */
  private[amoebagraph_tinkerpop] def sized[A](write: => A): A =
    try write
    catch
      case e @ (_: IdTooLarge | _: LabelTooLarge | _: PropertyKeyTooLarge | _: PropertyValueTooLarge) =>
        throw new IllegalArgumentException(e.getMessage, e)

  /** The properties of a key-value array (legal, as `ElementHelper.legalPropertyKeyValueArray` checks), encoded; the
    * id and label left out. A null value is no value, as for a provider without null values TinkerPop expects
    */
  private[amoebagraph_tinkerpop] def properties(keyValues: Seq[AnyRef]): Map[String, com.google.protobuf.ByteString] =
    keyValues.grouped(2).foldLeft(Map.empty[String, com.google.protobuf.ByteString]):
      case (props, Seq(key: String, value)) =>
        ElementHelper.validateProperty(key, value)
        if value == null then
          props - key
        else
          props.updated(key, ValueCodec.encode(value))
      // T.id and T.label
      case (props, _) => props
