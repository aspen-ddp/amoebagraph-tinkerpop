package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*

/** Waiting on AmoebaGraph's futures from TinkerPop's synchronous API. Only ever on a consumer thread (an application's
  * or a Gremlin Server worker's), never on Aspen's client context, whose work completes the futures waited on
  */
object Blocking:
  /** Longer than AmoebaGraph's 2 minute deadline for a commit of unknown outcome, so that its own error is reported */
  val Timeout: FiniteDuration = 5.minutes

  /** The future's value; its own exception if it fails; a `TimeoutException` if it has not completed after `Timeout` */
  def await[T](f: Future[T]): T = Await.result(f, Timeout)
