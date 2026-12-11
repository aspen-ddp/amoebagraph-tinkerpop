package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.amoebagraph.UserSnapshot

import java.util.concurrent.{Executors, TimeUnit}
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/** The latest snapshot of a database's users, for logins to be checked with no I/O.
  *
  * `first` is read by the caller before the server listens. `start` then reloads it every `interval`, waiting on a
  * daemon thread of its own (never the Aspen client's context). A load that fails, or takes longer than `interval`,
  * keeps the last snapshot and logs a warning: an Aspen outage neither locks everyone out nor cuts a removal short for
  * longer than it lasts.
  */
final class UserRefresh(load: () => Future[UserSnapshot], first: UserSnapshot, interval: FiniteDuration):

  @volatile private var latest: UserSnapshot = first

  /** The last snapshot loaded */
  def current: UserSnapshot = latest

  /** Begins refreshing every `interval`. Crash-only: it never stops */
  def start(): Unit =
    val scheduler = Executors.newSingleThreadScheduledExecutor: r =>
      val t = new Thread(r, "amoebagraph-user-refresh")
      t.setDaemon(true)
      t
    scheduler.scheduleWithFixedDelay(() => refresh(), interval.toMillis, interval.toMillis, TimeUnit.MILLISECONDS)

  private def refresh(): Unit =
    try latest = Await.result(load(), interval)
    catch case NonFatal(err) =>
      scribe.warn(s"Could not refresh the users (keeping the last ones read): $err")
