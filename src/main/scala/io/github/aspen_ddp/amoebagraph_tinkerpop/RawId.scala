package io.github.aspen_ddp.amoebagraph_tinkerpop

import com.google.protobuf.ByteString

/** The TinkerPop id of a vertex whose AmoebaGraph id is not a long, string or UUID TypedId */
final case class RawId(bytes: ByteString):
  override def toString: String =
    "raw:" + bytes.toByteArray.map(b => f"${b & 0xff}%02x").mkString
