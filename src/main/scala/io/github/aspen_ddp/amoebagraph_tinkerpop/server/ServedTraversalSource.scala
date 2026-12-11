package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.{GraphTraversal, GraphTraversalSource}
import org.apache.tinkerpop.gremlin.structure.Graph

/** The traversal source Gremlin Server serves: the graph's own, except that `io()` is refused.
  *
  * `io(file)` reads or writes a file of the server's filesystem, at any path the client names, as the server's user.
  * Every served request reaches it through this source: a traversal's bytecode is replayed on it, and a gremlin-lang
  * script's `g` is it (gremlin-lang takes only a traversal source). The refusal is in the source's class, not a
  * strategy, so nothing a request can name undoes it: `withStrategies`, `withoutStrategies` and the other source
  * methods return a clone, which `Object.clone` keeps of this class. In-process use of `graph.traversal()` keeps `io()`.
  */
final class ServedTraversalSource(graph: Graph) extends GraphTraversalSource(graph):
  override def io[S](file: String): GraphTraversal[S, S] =
    throw new UnsupportedOperationException(ServedTraversalSource.IoRefused)

object ServedTraversalSource:
  val IoRefused = "io() is not served: it would read or write the server's files"
