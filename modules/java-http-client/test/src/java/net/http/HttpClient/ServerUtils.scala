package snhttp.test.java.net.http

import java.io.{BufferedReader, IOException, InputStreamReader}
import java.nio.file.Paths

object ServerUtils {
  def usingEchoServer(f: Int => Unit): Unit = {
    val source = Paths.get(sys.env("MILL_TEST_RESOURCE_DIR"), "EchoServer.java")
    val server = new ProcessBuilder("java", source.toString)
      .redirectError(ProcessBuilder.Redirect.INHERIT)
      .start()
    try {
      val port = new BufferedReader(new InputStreamReader(server.getInputStream())).readLine()
      if (port == null) throw new IOException("Echo server exited before reporting its port")
      f(port.toInt)
    } finally {
      server.getOutputStream().close()
      server.getInputStream().close()
      server.waitFor(): Unit
    }
  }
}
