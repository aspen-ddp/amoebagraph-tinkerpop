package io.github.aspen_ddp.amoebagraph_tinkerpop.service

import io.github.aspen_ddp.amoebagraph.{IndexState, IndexedElement, PropertyIndex}
import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.Blocking
import org.apache.tinkerpop.gremlin.structure.service.{Service, ServiceRegistry}
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator

import java.util.{Collections, LinkedHashMap, Map as JMap, Set as JSet}
import scala.jdk.CollectionConverters.*

/** The `g.call()` services managing a graph's property indexes: `amoeba.index.declare`, `amoeba.index.drop` and
  * `amoeba.index.list`. Each blocks on the graph's database, outside the calling thread's transaction, and yields
  * maps of `element` (`vertex` or `edge`), `label`, `key`, `unique`, `state` (`Building`, `Ready` or `Failed`),
  * `reason` (Failed only) and `indexed` (Building only; a Long)
  */
object IndexServices:
  val Declare = "amoeba.index.declare"
  val Drop = "amoeba.index.drop"
  val List = "amoeba.index.list"

  private type Row = JMap[String, AnyRef]

  def registry(graph: AmoebaTinkerGraph): ServiceRegistry =
    val registry = new ServiceRegistry()
    registry.registerService(factory(Declare, describe(withUnique = true), params =>
      known(params, Set("label", "key", "unique", "element"))
      val (element, label, key) = target(params)
      val isUnique = unique(params)
      Blocking.await(graph.db.declareIndex(label, key, isUnique, element))
      current(graph, element, label, key)))
    registry.registerService(factory(Drop, describe(withUnique = false), params =>
      known(params, Set("label", "key", "element"))
      val (element, label, key) = target(params)
      val index = current(graph, element, label, key)
      Blocking.await(graph.db.dropIndex(label, key, element))
      index))
    registry.registerService(factory(List, Collections.emptyMap(), params =>
      known(params, Set.empty)
      Blocking.await(graph.db.listIndexes()).iterator.map(row)))
    registry

  private def describe(withUnique: Boolean): JMap[String, String] =
    val m = new LinkedHashMap[String, String]()
    m.put("label", "The vertex or edge label (required)")
    m.put("key", "The property key (required)")
    if withUnique then m.put("unique", "true for a unique index (optional, default false)")
    m.put("element", "'vertex' (default) or 'edge'")
    m

  /** Parameters outside `allowed` fail the call: a misspelled optional one (`uniqe`) would otherwise be ignored */
  private def known(params: JMap[?, ?], allowed: Set[String]): Unit =
    params.keySet.asScala.map(String.valueOf).toList.sorted.find(k => !allowed.contains(k)).foreach: k =>
      throw new IllegalArgumentException(s"Unknown parameter '$k'; the parameters are: ${allowed.toList.sorted.mkString(", ")}")

  private def target(params: JMap[?, ?]): (IndexedElement, String, String) =
    val element = params.get("element") match
      case null | "vertex" => IndexedElement.Vertex
      case "edge" => IndexedElement.Edge
      case other => throw new IllegalArgumentException(s"Parameter 'element' must be 'vertex' or 'edge', not: $other")
    (element, text(params, "label"), text(params, "key"))

  private def text(params: JMap[?, ?], name: String): String =
    params.get(name) match
      case s: String if s.nonEmpty => s
      case null => throw new IllegalArgumentException(s"Parameter '$name' is required")
      case other => throw new IllegalArgumentException(s"Parameter '$name' must be a non-empty string, not: $other")

  private def unique(params: JMap[?, ?]): Boolean =
    params.get("unique") match
      case null => false
      case b: java.lang.Boolean => b.booleanValue
      case other => throw new IllegalArgumentException(s"Parameter 'unique' must be true or false, not: $other")

  /** The index as listed now (a declared one may be already `Ready`) */
  private def current(graph: AmoebaTinkerGraph, element: IndexedElement, label: String, key: String): Iterator[Row] =
    Blocking.await(graph.db.listIndexes())
      .find(i => i.element == element && i.label == label && i.key == key)
      .map(row).iterator

  private def row(i: PropertyIndex): Row =
    val m = new LinkedHashMap[String, AnyRef]()
    m.put("element", if i.element == IndexedElement.Vertex then "vertex" else "edge")
    m.put("label", i.label)
    m.put("key", i.key)
    m.put("unique", java.lang.Boolean.valueOf(i.unique))
    i.state match
      case IndexState.Building => m.put("state", "Building")
      case IndexState.Ready => m.put("state", "Ready")
      case IndexState.Failed(reason) =>
        m.put("state", "Failed")
        m.put("reason", reason)
    i.indexed.foreach(n => m.put("indexed", java.lang.Long.valueOf(n)))
    m

  private def factory(serviceName: String, described: JMap[String, String], run: JMap[?, ?] => Iterator[Row])
  : Service.ServiceFactory[AnyRef, Row] =
    new Service.ServiceFactory[AnyRef, Row]:
      override def getName: String = serviceName
      override def getSupportedTypes: JSet[Service.Type] = Collections.singleton(Service.Type.Start)
      override def describeParams(): JMap[?, ?] = described
      override def createService(isStart: Boolean, params: JMap[?, ?]): Service[AnyRef, Row] =
        if !isStart then
          throw new UnsupportedOperationException(Service.Exceptions.cannotUseMidTraversal)
        new Service[AnyRef, Row]:
          override def getType: Service.Type = Service.Type.Start
          override def execute(ctx: Service.ServiceCallContext, params: JMap[?, ?]): CloseableIterator[Row] =
            CloseableIterator.of(run(params).asJava)
          override def close(): Unit = ()
