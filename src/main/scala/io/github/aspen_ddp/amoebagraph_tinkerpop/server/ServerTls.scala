package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.aspen.common.network.tls.Pem
import io.netty.handler.ssl.{SslContext, SslContextBuilder}
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.openssl.PEMParser

import java.io.StringReader
import java.security.cert.X509Certificate
import java.security.{MessageDigest, PrivateKey, Signature}
import scala.util.control.NonFatal

/** Where the server's certificate comes from */
enum TlsSetting:
  /** No TLS */
  case Off
  /** A certificate chain (leaf first) and its PKCS#8 private key, both PEM */
  case Files(cert: os.Path, key: os.Path)
  /** A directory holding `cert.pem` and `key.pem`, generated, self-signed, when it has neither */
  case Directory(dir: os.Path, extraNames: List[String])

/** A server's TLS context, its (leaf) certificate, and the `cert.pem` path when the certificate is a generated one */
final case class LoadedTls(context: SslContext, certificate: X509Certificate, generated: Option[os.Path])

/** A TLS setting that cannot be used. The message is one line. */
class TlsError(message: String) extends Exception(message)

object ServerTls:

  /** The server's TLS context for `setting`, for a server listening on `host`. The certificate and key are read once:
    * a renewed certificate takes effect on restart. Throws `TlsError` for `Off`, a missing or unreadable file, a key
    * that does not match the certificate, and a directory that is a file or holds only one of the two files.
    */
  def load(setting: TlsSetting, host: String): LoadedTls =
    setting match
      case TlsSetting.Off =>
        throw new TlsError("TLS is not enabled")
      case TlsSetting.Files(cert, key) =>
        build(cert, key, None)
      case TlsSetting.Directory(dir, extraNames) =>
        val (cert, key) = SelfSigned.ensure(dir, host, extraNames)
        build(cert, key, Some(cert))

  /** The SHA-256 of the certificate's DER encoding, as uppercase hex pairs joined with `:` */
  def fingerprint(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.getEncoded).map(b => f"${b & 0xff}%02X").mkString(":")

  private def build(certFile: os.Path, keyFile: os.Path, generated: Option[os.Path]): LoadedTls =
    val certText = readText(certFile)
    val keyText = readText(keyFile)
    val certificate =
      try
        val parser = new PEMParser(new StringReader(certText))
        try
          parser.readObject() match
            case h: X509CertificateHolder => new JcaX509CertificateConverter().getCertificate(h)
            case _ => throw new TlsError(s"$certFile does not contain a PEM certificate")
        finally
          parser.close()
      catch
        case e: TlsError => throw e
        case NonFatal(e) => throw new TlsError(s"Cannot read the certificate $certFile: ${oneLine(e)}")
    val key =
      try
        Pem.decodePrivateKey(keyText)
      catch
        case NonFatal(e) => throw new TlsError(s"Cannot read the private key $keyFile (PKCS#8 PEM expected): ${oneLine(e)}")
    if !matches(key, certificate) then
      throw new TlsError(s"The private key $keyFile does not match the certificate $certFile")
    val context =
      try
        SslContextBuilder.forServer(certFile.toIO, keyFile.toIO).protocols("TLSv1.3", "TLSv1.2").build()
      catch
        case NonFatal(e) => throw new TlsError(s"Cannot use the certificate $certFile and key $keyFile: ${oneLine(e)}")
    LoadedTls(context, certificate, generated)

  private def readText(path: os.Path): String =
    try
      os.read(path)
    catch
      case NonFatal(e) => throw new TlsError(s"Cannot read $path: ${oneLine(e)}")

  private def oneLine(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.getClass.getSimpleName).linesIterator.mkString(" ")

  /** Whether `key` is the private key of `cert`: a signature made with it verifies with the certificate's public key */
  private def matches(key: PrivateKey, cert: X509Certificate): Boolean =
    val algorithm = cert.getPublicKey.getAlgorithm match
      case "EC" | "ECDSA" => Some("SHA256withECDSA")
      case "RSA"          => Some("SHA256withRSA")
      case _              => None
    algorithm.exists: alg =>
      try
        val message = "amoebagraph-tinkerpop key check".getBytes("UTF-8")
        val signer = Signature.getInstance(alg)
        signer.initSign(key)
        signer.update(message)
        val signature = signer.sign()
        val verifier = Signature.getInstance(alg)
        verifier.initVerify(cert.getPublicKey)
        verifier.update(message)
        verifier.verify(signature)
      catch
        case NonFatal(_) => false
