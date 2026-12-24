package feature

import checkout.PortOwner

object Ports {
  val First: Int = 20000
  val Last: Int  = 29999
  val Size: Int  = 10

  private val Blocks = (Last - First + 1) / Size

  def inRange(port: Int): Boolean = port >= First && port <= Last

  def blockOf(port: Int): Int = Math.floorDiv(port - First, Size)

  def block(
    root: os.Path,
    used: Set[Int],
    owner: Int => PortOwner
  ): Option[Int] = {
    val start  = Integer.parseInt(Names.hash(root.toString), 16) % Blocks
    val inUse  = used.map(blockOf)
    val blocks = Iterator.range(0, Blocks).map(offset => (start + offset) % Blocks)
    blocks
      .filterNot(inUse)
      .map(block => First + block * Size)
      .find(first => (first until first + Size).forall(owner(_) == PortOwner.Nobody))
  }
}
