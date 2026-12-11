package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.aspen.common.network.tls.{CertificateAuthority, Pem, SecretFile}
import io.netty.buffer.{ByteBuf, Unpooled}
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.handler.ssl.{SslContextBuilder, SslHandler}
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.{BasicConstraints, Extension, GeneralName, GeneralNames, KeyUsage}
import org.bouncycastle.cert.jcajce.{JcaX509CertificateConverter, JcaX509v3CertificateBuilder}
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.security.{KeyPair, KeyPairGenerator, MessageDigest, PrivateKey}
import java.time.{Duration, Instant}
import java.util.{Date, UUID}
import scala.jdk.CollectionConverters.*

class ServerTlsSuite extends AnyFunSuite with Matchers:

  private def tempDir(): os.Path = os.temp.dir(prefix = "tls-suite")

  private def sans(cert: X509Certificate): Set[String] =
    cert.getSubjectAlternativeNames.asScala.map(_.get(1).toString).toSet

  private def sign(issuer: X509Certificate, issuerKey: PrivateKey, subject: String, key: KeyPair, ca: Boolean)
  : X509Certificate =
    val builder = new JcaX509v3CertificateBuilder(issuer, new BigInteger(64, new java.security.SecureRandom()),
      Date.from(Instant.now.minus(Duration.ofHours(1))), Date.from(Instant.now.plus(Duration.ofDays(30))),
      new X500Name(subject), key.getPublic)
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca))
    if ca then
      builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign))
    else
      builder.addExtension(Extension.subjectAlternativeName, false,
        new GeneralNames(new GeneralName(GeneralName.dNSName, "localhost")))
    val signer = new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey)
    new JcaX509CertificateConverter().getCertificate(builder.build(signer))

  /** Pushes bytes between two channels until neither has any left */
  private def pump(a: EmbeddedChannel, b: EmbeddedChannel): Unit =
    var moved = true
    while moved do
      moved = false
      for (from, to) <- List((a, b), (b, a)) do
        var out = from.readOutbound[ByteBuf]()
        while out != null do
          moved = true
          to.writeInbound(out)
          out = from.readOutbound[ByteBuf]()

  private def handshakePeerCertificates(server: io.netty.handler.ssl.SslContext): Int =
    val clientCtx = SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build()
    val sh = server.newHandler(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT)
    val ch = clientCtx.newHandler(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT)
    val serverChannel = new EmbeddedChannel(sh)
    val clientChannel = new EmbeddedChannel(ch)
    pump(serverChannel, clientChannel)
    ch.handshakeFuture().isSuccess shouldBe true
    val n = ch.engine().getSession.getPeerCertificates.length
    clientChannel.finishAndReleaseAll()
    serverChannel.finishAndReleaseAll()
    n

  test("the first ensure generates a certificate and a key with the specified modes and names"):
    val dir = tempDir() / "tls"
    val (certFile, keyFile) = SelfSigned.ensure(dir, "127.0.0.1", List("db.example.com"))
    certFile shouldBe dir / "cert.pem"
    keyFile shouldBe dir / "key.pem"
    os.perms(certFile) shouldBe os.PermSet.fromString("rw-r--r--")
    os.perms(keyFile) shouldBe os.PermSet.fromString("rw-------")
    os.perms(dir) shouldBe os.PermSet.fromString("rwx------")
    val cert = Pem.decodeCertificate(os.read(certFile))
    cert.getSubjectX500Principal.getName shouldBe "CN=AmoebaGraph Gremlin Server"
    cert.getBasicConstraints shouldBe -1
    cert.getExtendedKeyUsage.asScala should contain ("1.3.6.1.5.5.7.3.1")
    val tenYears = Instant.now.atZone(java.time.ZoneOffset.UTC).plusYears(10).toInstant
    Math.abs(Duration.between(tenYears, cert.getNotAfter.toInstant).toHours) should be <= 24L
    sans(cert) should contain allOf ("localhost", "127.0.0.1", "0:0:0:0:0:0:0:1", "db.example.com")
    os.list(dir).map(_.last).toSet shouldBe Set("cert.pem", "key.pem")
    val loaded = ServerTls.load(TlsSetting.Directory(dir, Nil), "127.0.0.1")
    loaded.generated shouldBe Some(certFile)

  test("a second ensure reuses the files whatever the names"):
    val dir = tempDir() / "tls"
    val (certFile, _) = SelfSigned.ensure(dir, "127.0.0.1", Nil)
    val before = ServerTls.fingerprint(Pem.decodeCertificate(os.read(certFile)))
    SelfSigned.ensure(dir, "localhost", List("other.example.com"))
    ServerTls.fingerprint(Pem.decodeCertificate(os.read(certFile))) shouldBe before

  test("a wildcard host is not a name of the certificate"):
    val (names, ips) = SelfSigned.subjectNames("0.0.0.0", Nil)
    (names ++ ips) should not contain "0.0.0.0"
    (names ++ ips) should not contain "::"
    (names ++ ips) should not contain "0:0:0:0:0:0:0:0"
    ips should contain ("127.0.0.1")

  test("an extra name that is an address is an IP address"):
    val (names, ips) = SelfSigned.subjectNames("127.0.0.1", List("10.1.2.3", "Db.Example.com"))
    ips should contain ("10.1.2.3")
    names should contain ("db.example.com")

  test("a directory holding only one file, and a file in place of a directory, are errors"):
    val dir = tempDir()
    os.write(dir / "key.pem", "x")
    a [TlsError] should be thrownBy ServerTls.load(TlsSetting.Directory(dir, Nil), "127.0.0.1")
    val dir2 = tempDir()
    os.write(dir2 / "cert.pem", "x")
    a [TlsError] should be thrownBy ServerTls.load(TlsSetting.Directory(dir2, Nil), "127.0.0.1")
    val file = tempDir() / "file"
    os.write(file, "x")
    a [TlsError] should be thrownBy ServerTls.load(TlsSetting.Directory(file, Nil), "127.0.0.1")

  test("a directory that cannot be written is an error naming the file"):
    assume(System.getProperty("user.name") != "root", "root writes any directory")
    val dir = tempDir()
    os.perms.set(dir, "r-x------")
    try
      val e = the [TlsError] thrownBy ServerTls.load(TlsSetting.Directory(dir, Nil), "127.0.0.1")
      e.getMessage should include ((dir / "key.pem").toString)
      e.getMessage.linesIterator.size shouldBe 1
      os.list(dir) shouldBe empty
    finally os.perms.set(dir, "rwx------")

  test("Off is an error"):
    a [TlsError] should be thrownBy ServerTls.load(TlsSetting.Off, "127.0.0.1")

  test("a supplied chain is presented whole"):
    val ca = CertificateAuthority.create(UUID.randomUUID())
    val intermediateKey = CertificateAuthority.generateKeyPair()
    val intermediate = sign(ca.certificate, ca.privateKey, "CN=Test Intermediate", intermediateKey, ca = true)
    val leafKey = CertificateAuthority.generateKeyPair()
    val leaf = sign(intermediate, intermediateKey.getPrivate, "CN=Test Leaf", leafKey, ca = false)
    val dir = tempDir()
    os.write(dir / "chain.pem", Pem.encodeCertificate(leaf) + Pem.encodeCertificate(intermediate))
    os.write(dir / "key.pem", Pem.encodePrivateKey(leafKey.getPrivate))
    val loaded = ServerTls.load(TlsSetting.Files(dir / "chain.pem", dir / "key.pem"), "127.0.0.1")
    loaded.generated shouldBe None
    loaded.certificate shouldBe leaf
    handshakePeerCertificates(loaded.context) shouldBe 2

  test("an RSA key and its certificate load"):
    val gen = KeyPairGenerator.getInstance("RSA")
    gen.initialize(2048)
    val rsa = gen.generateKeyPair()
    val ecKey = CertificateAuthority.generateKeyPair()
    val self = {
      val name = new X500Name("CN=rsa")
      val builder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date.from(Instant.now.minus(Duration.ofHours(1))),
        Date.from(Instant.now.plus(Duration.ofDays(30))), name, rsa.getPublic)
      new JcaX509CertificateConverter().getCertificate(
        builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(rsa.getPrivate)))
    }
    val dir = tempDir()
    os.write(dir / "cert.pem", Pem.encodeCertificate(self))
    os.write(dir / "key.pem", Pem.encodePrivateKey(rsa.getPrivate))
    val loaded = ServerTls.load(TlsSetting.Files(dir / "cert.pem", dir / "key.pem"), "127.0.0.1")
    handshakePeerCertificates(loaded.context) shouldBe 1

  test("a key that does not match the certificate is an error"):
    val (certFile, _) = SelfSigned.ensure(tempDir() / "a", "127.0.0.1", Nil)
    val other = CertificateAuthority.generateKeyPair()
    val keyFile = tempDir() / "key.pem"
    SecretFile.write(keyFile, Pem.encodePrivateKey(other.getPrivate).getBytes(StandardCharsets.UTF_8))
    val e = the [TlsError] thrownBy ServerTls.load(TlsSetting.Files(certFile, keyFile), "127.0.0.1")
    e.getMessage should include ("does not match")
    e.getMessage should not include "\n"

  test("a missing file is an error naming it"):
    val (certFile, _) = SelfSigned.ensure(tempDir() / "a", "127.0.0.1", Nil)
    val missing = tempDir() / "nokey.pem"
    val e = the [TlsError] thrownBy ServerTls.load(TlsSetting.Files(certFile, missing), "127.0.0.1")
    e.getMessage should include (missing.toString)
    val e2 = the [TlsError] thrownBy ServerTls.load(TlsSetting.Files(missing, missing), "127.0.0.1")
    e2.getMessage should include (missing.toString)

  test("the fingerprint is the SHA-256 of the encoding as colon-separated uppercase hex"):
    val (certFile, _) = SelfSigned.ensure(tempDir() / "a", "127.0.0.1", Nil)
    val cert = Pem.decodeCertificate(os.read(certFile))
    val expected = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded).map(b => "%02X".format(b & 0xff))
    ServerTls.fingerprint(cert) shouldBe expected.mkString(":")
    ServerTls.fingerprint(cert) should fullyMatch regex "([0-9A-F]{2}:){31}[0-9A-F]{2}"
