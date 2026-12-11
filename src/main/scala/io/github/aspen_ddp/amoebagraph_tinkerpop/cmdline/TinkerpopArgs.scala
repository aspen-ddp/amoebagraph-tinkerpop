package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph_tinkerpop.server.{GremlinService, TlsSetting}
import io.github.aspen_ddp.aspen.cmdline.{ClientArgs, ProgramArgs}

/** The options of every `amoebagraph-tinkerpop` command
  *
  * @param name the database's name
  * @param server the Gremlin Server options of `serve`
  * @param tls `serve`'s TLS options as given, which `Main.checkArgs` checks and `server.tls` is set from
  */
case class TinkerpopArgs(mode: String = "",
                         client: ClientArgs = ClientArgs(),
                         name: String = "",
                         server: GremlinService.Options = GremlinService.Options(),
                         tls: TlsOptions = TlsOptions()) extends ProgramArgs[TinkerpopArgs]:
  def withMode(mode: String): TinkerpopArgs = copy(mode = mode)
  def withClient(client: ClientArgs): TinkerpopArgs = copy(client = client)

  /** These TLS options, and `server.tls` set from them */
  def withTls(tls: TlsOptions): TinkerpopArgs = copy(tls = tls, server = server.copy(tls = tls.setting))

/** `serve`'s `--tls-cert`, `--tls-key`, `--tls-dir` and `--tls-name`, as given */
case class TlsOptions(cert: Option[os.Path] = None, key: Option[os.Path] = None, dir: Option[os.Path] = None,
                      names: List[String] = Nil):

  /** The setting these options choose, when they are a combination `Main.checkArgs` accepts */
  def setting: TlsSetting =
    (dir, cert, key) match
      case (Some(d), _, _)          => TlsSetting.Directory(d, names)
      case (None, Some(c), Some(k)) => TlsSetting.Files(c, k)
      case _                        => TlsSetting.Off
