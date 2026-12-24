package checkout

import java.net.{InetAddress, ServerSocket}

class PortOwnerSuite extends munit.FunSuite {
  private def listening[A](address: String)(check: Int => A): A = {
    val socket = new ServerSocket(0, 1, InetAddress.getByName(address))
    try check(socket.getLocalPort)
    finally socket.close()
  }

  private def freePort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  test("a free port has no owner") {
    assertEquals(PortOwner.of(freePort()), PortOwner.Nobody)
  }

  test("a listener on 127.0.0.1 only takes the port") {
    listening("127.0.0.1")(port => assert(PortOwner.listening(port), port))
  }

  test("a port this process listens on belongs to its working directory") {
    assume(os.proc("sh", "-c", "command -v lsof").call(check = false).exitCode == 0, "lsof is not installed")
    listening("127.0.0.1")(port => assertEquals(PortOwner.of(port), PortOwner.Directory(os.Path(os.pwd.toNIO.toRealPath()))))
  }

  test("without lsof a taken port is Unknown") {
    listening("127.0.0.1")(port => assertEquals(PortOwner.of(port, lsof = "no-such-lsof"), PortOwner.Unknown))
  }
}
