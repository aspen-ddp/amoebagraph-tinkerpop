package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator

import java.lang.ref.{Cleaner, Reference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.control.NoStackTrace
import scala.util.Failure

/** AmoebaGraph's push-based walks as TinkerPop's iterators */
object WalkIterator:

  /** The walk starts on the first hasNext. At most one element is handed over at a time */
  def apply[A](walk: (A => Future[Unit]) => Future[Unit]): CloseableIterator[A] = new Facade(new Handover(walk))

  def ofSeq[A](elements: Seq[A]): CloseableIterator[A] = CloseableIterator.of(elements.iterator.asJava)

  /** Fails the walk's pending `fn` when its iterator is closed or collected. Ends the walk; never reported */
  private object WalkClosed extends Exception("The walk's iterator was closed") with NoStackTrace

  /** Closes the handovers of iterators dropped without `close`, once they are unreachable */
  private val cleaner: Cleaner = Cleaner.create()

  /** Built here rather than in `Facade`, where a lambda naming its `handover` would capture the facade itself */
  private def closing(handover: Handover[?]): Runnable = () => handover.close()

  /** The iterator the consumer holds. The walk's `fn` reaches only the `Handover`, never this, so an iterator dropped
    * without `close` becomes unreachable while its walk still waits; the cleaner then closes the handover, which fails
    * the walk's pending `fn` and so ends the walk. The cleaner's action captures the handover only.
    */
  private final class Facade[A](handover: Handover[A]) extends CloseableIterator[A]:
    private val cleanable = cleaner.register(this, closing(handover))

    // The fences keep this facade reachable until the call returns. Without them the JIT may treat it as unreachable
    // once the handover is read, and a GC during a long wait in hasNext would let the cleaner close the handover under
    // the call, ending a walk that still has elements
    override def hasNext: Boolean =
      try handover.hasNext
      finally Reference.reachabilityFence(this)

    override def next(): A =
      try handover.next()
      finally Reference.reachabilityFence(this)
    // Runs the cleaner's action at most once, here or by the cleaner. The handover's close may also run from its own
    // hasNext, on an interrupt: it is idempotent
    override def close(): Unit = cleanable.clean()

  /** A one-slot handover between the walk, on Aspen's client context, and the consumer, on its own thread.
    *
    * The walk's `fn(a)` puts `a` in the slot with a fresh promise and returns that promise's future, so the walk waits
    * there and no thread is held. `next` takes the element and keeps its promise; the consumer's following `hasNext`
    * completes it, letting the walk continue, and waits (with `Blocking`'s timeout) for the slot to fill or the walk to
    * end. `close` fails the pending promise with `WalkClosed`, run by the consumer, by an interrupt of the consumer's wait
    * (which `hasNext` throws as TinkerPop's `TraversalInterruptedException`, the interrupt flag kept) or, for an
    * iterator dropped without `close`, by the cleaner (see `Facade`). It must therefore not reference the `Facade`.
    *
    * The lock is held only to read and change the fields below, never while waiting, so the walk's `fn` never blocks
    * on the consumer. Promises are completed outside it.
    */
  private final class Handover[A](walk: (A => Future[Unit]) => Future[Unit]):
    private val lock = new Object
    private var started = false
    private var closed = false
    private var ended = false
    private var failure: Throwable | Null = null
    // The element handed over and not yet taken, with the promise its fn returned
    private var slot: Option[(A, Promise[Unit])] = None
    // The promise of the element last taken: the walk waits on it until the consumer asks for the next one
    private var taken: Promise[Unit] | Null = null
    // Completed when the slot fills or the walk ends; replaced before each wait
    private var signal: Promise[Unit] = Promise()

    private def fn(a: A): Future[Unit] =
      val p = Promise[Unit]()
      val accepted = lock.synchronized:
        if closed then
          false
        else
          slot = Some((a, p))
          signal.trySuccess(())
          true
      if accepted then
        p.future
      else
        Future.failed(WalkClosed)

    private def walkEnded(result: scala.util.Try[Unit]): Unit = lock.synchronized:
      ended = true
      result match
        case Failure(WalkClosed) => ()
        case Failure(e) if !closed => failure = e
        case _ => ()
      signal.trySuccess(())

    private def start(): Unit =
      val f =
        try walk(fn)
        catch case scala.util.control.NonFatal(e) => Future.failed(e)
      f.onComplete(walkEnded)(using ExecutionContext.parasitic)

    def hasNext: Boolean =
      var result: Option[Boolean] = None
      while result.isEmpty do
        var startNow = false
        var release: Promise[Unit] | Null = null
        var waitOn: Future[Unit] | Null = null
        lock.synchronized:
          if closed then
            result = Some(false)
          else if slot.nonEmpty then
            result = Some(true)
          else if ended then
            if failure != null then
              throw failure.nn
            result = Some(false)
          else
            if !started then
              started = true
              startNow = true
            if signal.isCompleted then
              signal = Promise()
            waitOn = signal.future
            release = taken
            taken = null
        if result.isEmpty then
          if startNow then
            start()
          if release != null then
            release.nn.trySuccess(())
          // An interrupt (Gremlin Server's evaluation timeout) gives the walk up: closed, its next fn fails
          try Blocking.await(waitOn.nn)
          catch
            case e: TraversalInterruptedException =>
              close()
              throw e
      result.get

    def next(): A =
      if !hasNext then
        throw new NoSuchElementException("The walk has ended")
      lock.synchronized:
        slot match
          case Some((a, p)) =>
            slot = None
            taken = p
            a
          // Closed from another thread since hasNext
          case None => throw new NoSuchElementException("The walk's iterator was closed")

    def close(): Unit =
      val pending = lock.synchronized:
        if closed then
          Nil
        else
          closed = true
          val ps = slot.map(_._2).toList ++ Option(taken).map(_.nn).toList
          slot = None
          taken = null
          signal.trySuccess(())
          ps
      pending.foreach(_.tryFailure(WalkClosed))
