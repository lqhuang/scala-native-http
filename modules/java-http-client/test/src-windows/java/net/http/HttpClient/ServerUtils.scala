package snhttp.test.java.net.http

import java.io.{BufferedInputStream, ByteArrayInputStream, ByteArrayOutputStream}
import java.io.{DataInputStream, IOException}
import java.net.{InetAddress, ServerSocket, Socket, SocketException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.{GZIPInputStream, InflaterInputStream}

import scala.util.Using

object ServerUtils {
  def usingEchoServer(f: Int => Unit): Unit = {
    val listener = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    val stopped = new CountDownLatch(1)
    val active = new AtomicReference[Socket]()
    def closeActive(): Unit = Option(active.getAndSet(null)).foreach(_.close())

    val worker = new Thread(() => {
      try {
        while (stopped.getCount != 0) {
          val socket = listener.accept()
          active.set(socket)
          try {
            if (stopped.getCount != 0) handle(socket, stopped)
          } catch {
            case _: IOException => () // A client can disconnect while we read or write.
          } finally closeActive()
        }
      } catch {
        case _: SocketException if stopped.getCount == 0 => () // Shutdown interrupts accept.
      }
    }, "echo-server")
    worker.start()
    try f(listener.getLocalPort)
    finally {
      stopped.countDown()
      listener.close()
      closeActive()
      worker.join()
    }
  }

  private def handle(socket: Socket, stopped: CountDownLatch): Unit = {
    val in = new DataInputStream(new BufferedInputStream(socket.getInputStream))
    val out = socket.getOutputStream
    def line(): String =
      Iterator.continually(in.readUnsignedByte().toChar)
        .takeWhile(_ != '\n').mkString.stripSuffix("\r")

    val route = line().split(" ", 3) match {
      case Array(method, target, _) => (method, target.takeWhile(_ != '?'))
      case _                        => throw new IOException("Malformed HTTP request line")
    }
    val headers = Iterator.continually(line()).takeWhile(_.nonEmpty).map { header =>
      val (name, value) = header.span(_ != ':')
      name.toLowerCase(Locale.ROOT) -> value.drop(1).trim
    }.toMap
    val expect = headers.getOrElse("expect", "")
    if (expect.equalsIgnoreCase("100-continue"))
      out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(US_ASCII))

    val length = headers.get("content-length")
    val body = if (headers.get("transfer-encoding").exists(_.equalsIgnoreCase("chunked"))) {
      val chunks = new ByteArrayOutputStream()
      val sizes = Iterator.continually(Integer.parseInt(line().takeWhile(_ != ';'), 16))
      sizes.takeWhile(_ != 0).foreach { size =>
        chunks.write(in.readNBytes(size))
        val _ = line() // CRLF after the chunk data
      }
      while (line().nonEmpty) () // trailers
      chunks.toByteArray
    } else in.readNBytes(length.fold(0)(_.toInt))

    def reply(status: String, bytes: Array[Byte]): Unit = {
      val head = s"HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
        s"Content-Length: ${bytes.length}\r\nConnection: close\r\n\r\n"
      out.write(head.getBytes(US_ASCII))
      if (bytes.nonEmpty) out.write(bytes)
    }

    route match {
      case ("GET", "/never") => stopped.await()
      case ("POST", "/expect") =>
        reply("200 OK", s"$expect|${length.getOrElse("-1")}".getBytes(US_ASCII))
      case ("POST", "/echo") =>
        val stream = new ByteArrayInputStream(body)
        val decoded = headers.get("content-encoding") match {
          case Some("gzip")    => new GZIPInputStream(stream)
          case Some("deflate") => new InflaterInputStream(stream)
          case _               => stream
        }
        reply("200 OK", Using.resource(decoded)(_.readAllBytes()))
      case _ => reply("404 Not Found", Array.emptyByteArray)
    }
  }
}
