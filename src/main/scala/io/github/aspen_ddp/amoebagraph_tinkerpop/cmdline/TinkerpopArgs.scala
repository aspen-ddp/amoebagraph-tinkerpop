package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph_tinkerpop.server.GremlinService
import io.github.aspen_ddp.aspen.cmdline.{ClientArgs, ProgramArgs}

/** The options of every `amoebagraph-tinkerpop` command
  *
  * @param name the database's name
  * @param server the Gremlin Server options of `serve`
  */
case class TinkerpopArgs(mode: String = "",
                         client: ClientArgs = ClientArgs(),
                         name: String = "",
                         server: GremlinService.Options = GremlinService.Options()) extends ProgramArgs[TinkerpopArgs]:
  def withMode(mode: String): TinkerpopArgs = copy(mode = mode)
  def withClient(client: ClientArgs): TinkerpopArgs = copy(client = client)
