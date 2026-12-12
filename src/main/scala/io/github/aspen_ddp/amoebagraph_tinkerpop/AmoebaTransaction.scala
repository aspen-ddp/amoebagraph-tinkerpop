package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.GraphTransaction
import io.github.aspen_ddp.amoebagraph.error.{IndexedValueTooLarge, UniqueValueInUse}
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.Blocking
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException
import org.apache.tinkerpop.gremlin.structure.util.{AbstractThreadLocalTransaction, TransactionException}

import scala.util.control.NonFatal

/** The graph's thread-local transaction: each thread has at most one open `GraphTransaction`, opened on first use (by
  * TinkerPop's default read-write behaviour) and ended by its commit or rollback.
  *
  * A commit with no writes discards the `GraphTransaction` rather than commit it: its reads would gain nothing from
  * validation, and it could fail `ReadConflict` (docs/Design.md, "Elements and transactions"). A commit with writes
  * waits for AmoebaGraph's commit; any failure is thrown as a `TransactionException` with AmoebaGraph's error as its
  * cause and its message; a unique value in use is a `UniqueConstraintViolation`, an indexed value over the limit an
  * `IndexedValueRefused`. An interrupt of the wait (the interrupt flag kept) is one too, the commit's outcome unknown.
  * Either way the thread's transaction has ended: the next use opens a new one.
  */
final class AmoebaTransaction(graph: AmoebaTinkerGraph) extends AbstractThreadLocalTransaction(graph):

  private final class Open(val gtx: GraphTransaction):
    var wrote = false

  private val current = new ThreadLocal[Open | Null]

  override def isOpen: Boolean = current.get() != null

  override protected def doOpen(): Unit = current.set(Open(graph.db.newTransaction()))

  override protected def doCommit(): Unit =
    val open = end()
    if open != null && open.nn.wrote then
      try Blocking.await(open.nn.gtx.commit())
      catch
        // The commit runs on: only the wait for it was given up (Gremlin Server's evaluation timeout)
        case e: TraversalInterruptedException =>
          throw new TransactionException("The wait for the commit was interrupted; it may have committed", e)
        case e: UniqueValueInUse => throw new UniqueConstraintViolation(e.label, e.key, e)
        case e: IndexedValueTooLarge => throw new IndexedValueRefused(e.label, e.key, e)
        case NonFatal(e) => throw new TransactionException(e.getMessage, e)

  // Nothing was written to Aspen: the buffered writes are dropped with the transaction
  override protected def doRollback(): Unit = end()

  /** This thread's transaction, opened if none is (or failing as the read-write behaviour says) */
  private[amoebagraph_tinkerpop] def gtx: GraphTransaction =
    readWrite()
    val open = current.get()
    if open == null then
      throw new IllegalStateException("No transaction is open on this thread")
    open.nn.gtx

  /** Marks this thread's transaction as having buffered a write, so its commit commits */
  private[amoebagraph_tinkerpop] def wrote(): Unit =
    val open = current.get()
    if open != null then
      open.nn.wrote = true

  private def end(): Open | Null =
    val open = current.get()
    current.remove()
    open
