package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException

import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*

/** Waiting on AmoebaGraph's futures from TinkerPop's synchronous API. Only ever on a consumer thread (an application's
  * or a Gremlin Server worker's), never on Aspen's client context, whose work completes the futures waited on
  */
object Blocking:
  /** Longer than AmoebaGraph's 2 minute deadline for a commit of unknown outcome, so that its own error is reported */
  val Timeout: FiniteDuration = 5.minutes

  /** The future's value; its own exception if it fails; a `TimeoutException` if it has not completed after `Timeout`.
    *
    * An interrupt of the waiting thread (Gremlin Server's evaluation timeout interrupts its worker) gives up the wait:
    * TinkerPop's `TraversalInterruptedException` is thrown and the thread's interrupt flag is set again. The future
    * itself runs on; a commit interrupted so may still commit
    */
  def await[T](f: Future[T]): T =
    try Await.result(f, Timeout)
    catch
      case e: InterruptedException =>
        Thread.currentThread.interrupt()
        val interrupted = new TraversalInterruptedException()
        interrupted.initCause(e)
        throw interrupted
