package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.aspen.common.network.tls.{CertificateAuthority, Pem, SecretFile}
import io.netty.util.NetUtil
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.{BasicConstraints, ExtendedKeyUsage, Extension, GeneralName, GeneralNames,
  KeyPurposeId, KeyUsage}
import org.bouncycastle.cert.jcajce.{JcaX509CertificateConverter, JcaX509ExtensionUtils, JcaX509v3CertificateBuilder}
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.security.cert.X509Certificate
import java.security.{KeyPair, SecureRandom}
import java.time.{Duration, Instant, ZoneOffset}
import java.util.Date
import scala.util.control.NonFatal

/** The self-signed certificate of `serve --tls-dir`: EC P-256, valid for 10 years, subject `CN=AmoebaGraph Gremlin
  * Server`, not a CA, `serverAuth`, with the names the server is reached by as subject alternative names.
  */
object SelfSigned:

  val Subject = "CN=AmoebaGraph Gremlin Server"
  val ValidityYears = 10
  private val dirPerms = os.PermSet.fromString("rwx------")
  private val certPerms = os.PermSet.fromString("rw-r--r--")
  private val random = new SecureRandom()

  /** The `(cert.pem, key.pem)` of `dir`. When the directory holds neither it is created (mode 0700) and both are
    * generated; otherwise they are used as they are, whatever `host` and `extraNames` are. Throws `TlsError` when
    * `dir` is a file or holds one of the two only, or when generating fails to write. Two processes generating at once
    * end up with one pair: the key is written first, and only its writer writes the certificate.
    */
  def ensure(dir: os.Path, host: String, extraNames: List[String]): (os.Path, os.Path) =
    val cert = dir / "cert.pem"
    val key = dir / "key.pem"
    if os.exists(dir) && !os.isDir(dir) then
      throw new TlsError(s"$dir is not a directory")
    if !os.exists(cert) && !os.exists(key) then
      try
        os.makeDir.all(dir, dirPerms)
      catch
        case NonFatal(e) => throw new TlsError(s"Cannot create $dir: ${oneLine(e)}")
      generate(cert, key, host, extraNames)
    if !waitFor(cert) then
      throw new TlsError(s"$dir holds key.pem but not cert.pem: delete it to generate a new pair")
    if !os.exists(key) then
      throw new TlsError(s"$dir holds cert.pem but not key.pem: delete it to generate a new pair")
    (cert, key)

  /** The `(DNS names, IP addresses)` the certificate is valid for when the server listens on `host`: `localhost`,
    * `127.0.0.1`, `::1`, `host` unless it is a wildcard, this machine's name and every address of its network
    * interfaces (`OriginCheck.ownHosts`), and `extraNames`, each a name or an address
    */
  def subjectNames(host: String, extraNames: List[String]): (Set[String], Set[String]) =
    val all = OriginCheck.ownHosts(host) ++ Set("localhost", "127.0.0.1", "::1").map(OriginCheck.normalise) ++
      extraNames.map(OriginCheck.normalise).filter(_.nonEmpty)
    val (ips, names) = all.partition(n => NetUtil.isValidIpV4Address(n) || NetUtil.isValidIpV6Address(n))
    (names, ips)

  private def waitFor(path: os.Path): Boolean =
    val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos
    while !os.exists(path) && System.nanoTime() < deadline do
      Thread.sleep(50)
    os.exists(path)

  private def generate(cert: os.Path, key: os.Path, host: String, extraNames: List[String]): Unit =
    // Built and signed before anything is written: only an I/O failure or a crash can leave key.pem alone
    val pair = CertificateAuthority.generateKeyPair()
    val certificate = selfSign(pair, host, extraNames)
    try
      SecretFile.write(key, Pem.encodePrivateKey(pair.getPrivate).getBytes(StandardCharsets.UTF_8), createNew = true)
    catch
      case _: FileAlreadyExistsException => return // lost the race: the winner writes the certificate
      case NonFatal(e) => throw new TlsError(s"Cannot write $key: ${oneLine(e)}")
    // Moved into place whole: a process finding cert.pem never reads half of it
    val partial = cert / os.up / ".cert.pem.partial"
    try
      os.write.over(partial, Pem.encodeCertificate(certificate).getBytes(StandardCharsets.UTF_8), certPerms)
      os.perms.set(partial, certPerms) // not narrowed by a umask
      os.move(partial, cert, atomicMove = true)
    catch
      case NonFatal(e) => throw new TlsError(s"Cannot write $cert: ${oneLine(e)}")

  private def selfSign(pair: KeyPair, host: String, extraNames: List[String]): X509Certificate =
    val (dnsNames, ips) = subjectNames(host, extraNames)
    val name = new X500Name(Subject)
    val builder = new JcaX509v3CertificateBuilder(
      name,
      new BigInteger(127, random).add(BigInteger.ONE),
      // Backdated by an hour to tolerate clock skew between machines
      Date.from(Instant.now.minus(Duration.ofHours(1))),
      Date.from(Instant.now.atZone(ZoneOffset.UTC).plusYears(ValidityYears).toInstant),
      name,
      pair.getPublic)
    val sans = dnsNames.toList.sorted.map(n => new GeneralName(GeneralName.dNSName, n)) ++
      ips.toList.sorted.map(a => new GeneralName(GeneralName.iPAddress, a))
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature))
    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
    builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(sans.toArray))
    builder.addExtension(Extension.subjectKeyIdentifier, false,
      new JcaX509ExtensionUtils().createSubjectKeyIdentifier(pair.getPublic))
    val signer = new JcaContentSignerBuilder("SHA256withECDSA").build(pair.getPrivate)
    new JcaX509CertificateConverter().getCertificate(builder.build(signer))

  private def oneLine(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.getClass.getSimpleName).linesIterator.mkString(" ")
