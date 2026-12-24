package feature

import checkout.PortOwner

class PortsSuite extends munit.FunSuite {
  private val inv                       = os.root / "work" / "inv"
  private val free: Int => PortOwner    = _ => PortOwner.Nobody
  private def first(root: os.Path): Int = Ports.block(root, used = Set.empty, free).get

  test("the block depends on the path and stays in the range") {
    val blocks = (1 to 200).map(i => first(os.root / "work" / s"feature-$i"))
    assert(blocks.forall(port => port >= Ports.First && port + Ports.Size - 1 <= Ports.Last && port % Ports.Size == 0), blocks)
    assert(blocks.distinct.size > 150, blocks.distinct.size)
    assertEquals(first(inv), first(inv))
  }

  test("a block with a port another checkout uses is skipped") {
    val next = Ports.block(inv, used = Set(first(inv) + 3), free)
    assert(next.exists(_ != first(inv)), next)
  }

  test("a block with a port somebody listens on is skipped, whoever it is") {
    List(PortOwner.Unknown, PortOwner.Directory(inv)).foreach { owner =>
      val next = Ports.block(inv, Set.empty, port => if (port == first(inv) + 9) owner else PortOwner.Nobody)
      assert(next.exists(_ != first(inv)), next)
    }
  }

  test("after the last block it goes on with the first one") {
    val onlyTheFirst = Ports.block(inv, used = (Ports.First + Ports.Size to Ports.Last).toSet, free)
    assertEquals(onlyTheFirst, Some(Ports.First))
  }

  test("with every block taken there is none") {
    assertEquals(Ports.block(inv, used = (Ports.First to Ports.Last).toSet, free), None)
  }
}
