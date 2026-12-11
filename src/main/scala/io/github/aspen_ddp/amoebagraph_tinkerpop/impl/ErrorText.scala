package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

/** Errors as the one-line messages the command line prints */
object ErrorText:

  /** `e`'s message on one line, its lines joined by spaces, or its class's name when it has none */
  def oneLine(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.getClass.getSimpleName).linesIterator.mkString(" ")
