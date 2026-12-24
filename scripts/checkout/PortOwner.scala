package checkout

import java.net.{InetSocketAddress, Socket}
import scala.util.{Try, Using}

enum PortOwner {
  case Nobody
  case Directory(path: os.Path)
  case Unknown
}

object PortOwner {
  def listening(port: Int): Boolean =
    List("127.0.0.1", "::1").exists(host => Using(new Socket())(_.connect(new InetSocketAddress(host, port), 500)).isSuccess)

  def of(port: Int, lsof: String = "lsof"): PortOwner =
    if (!listening(port)) Nobody
    else
      run(lsof, "-w", "-nP", s"-iTCP:$port", "-sTCP:LISTEN", "-t")
        .flatMap(pid => run(lsof, "-w", "-a", "-p", pid, "-d", "cwd", "-Fn"))
        .collectFirst { case s"n/$path" => Directory(os.root / os.RelPath(path)) }
        .getOrElse(Unknown)

  private def run(command: String*): List[String] =
    Try(os.proc(command).call(check = false, stderr = os.Pipe, destroyOnExit = false).out.lines().toList).getOrElse(Nil)
}
