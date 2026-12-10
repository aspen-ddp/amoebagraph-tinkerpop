package io.github.aspen_ddp.amoebagraph_tinkerpop.codec

import com.google.protobuf.ByteString
import io.github.aspen_ddp.amoebagraph.{GraphId, TypedId}
import io.github.aspen_ddp.amoebagraph_tinkerpop.RawId
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.UUID

class IdCodecSuite extends AnyFunSuite with Matchers:

  test("integral types share one id"):
    val expected = Some(TypedId.LongId(1).toGraphId)
    IdCodec.toGraphId(1.toByte) shouldBe expected
    IdCodec.toGraphId(1.toShort) shouldBe expected
    IdCodec.toGraphId(1) shouldBe expected
    IdCodec.toGraphId(1L) shouldBe expected

  test("string \"1\" differs from 1"):
    IdCodec.toGraphId("1") should not be IdCodec.toGraphId(1)

  test("uuid round-trips"):
    val u = UUID.randomUUID()
    IdCodec.toGraphId(u) shouldBe Some(TypedId.UuidId(u).toGraphId)
    IdCodec.fromGraphId(IdCodec.toGraphId(u).get) shouldBe u

  test("values round-trip through fromGraphId"):
    val values: List[AnyRef] = List(java.lang.Long.valueOf(7L), "a", UUID.randomUUID())
    for x <- values do
      IdCodec.fromGraphId(IdCodec.toGraphId(x).get) shouldBe x

  test("floats, doubles and other objects are refused"):
    IdCodec.toGraphId(1.0) shouldBe None
    IdCodec.toGraphId(1.0f) shouldBe None
    IdCodec.toGraphId(new Object) shouldBe None
    IdCodec.toGraphId(null) shouldBe None
    IdCodec.isSupported(1.0) shouldBe false
    IdCodec.isSupported(1) shouldBe true

  test("ids not made here round-trip"):
    val ids = List(
      TypedId.IntId(1).toGraphId,
      TypedId.DoubleId(2.5).toGraphId,
      GraphId(ByteString.copyFrom(Array[Byte](1, 2))))
    for g <- ids do
      val out = IdCodec.fromGraphId(g)
      out shouldBe a[RawId]
      IdCodec.toGraphId(out) shouldBe Some(g)

  test("raw id prints as hex"):
    RawId(ByteString.copyFrom(Array[Byte](1, -1))).toString shouldBe "raw:01ff"

  test("an element's id is used"):
    import org.apache.tinkerpop.gremlin.structure.Element
    val e = java.lang.reflect.Proxy.newProxyInstance(
      classOf[Element].getClassLoader, Array[Class[?]](classOf[Element]),
      (_, m, _) => if m.getName == "id" then java.lang.Long.valueOf(5L) else null).asInstanceOf[Element]
    IdCodec.toGraphId(e) shouldBe Some(TypedId.LongId(5).toGraphId)

  test("generated ids are distinct UUIDs"):
    val a = IdCodec.generate()
    val b = IdCodec.generate()
    a should not be b
    TypedId.decode(a).get.isInstanceOf[TypedId.UuidId] shouldBe true
