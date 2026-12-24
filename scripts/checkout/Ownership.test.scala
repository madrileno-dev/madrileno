package checkout

class OwnershipSuite extends munit.FunSuite {
  private val me     = os.root / "work" / "inv"
  private val other  = os.root / "work" / "shop"
  private val exists = Set(me, other)

  private def of(comment: String): Owner = Ownership.of(Some(comment), me, exists)

  test("a comment names this checkout, another one, or one that is gone") {
    assertEquals(of(Ownership.text(me)), Owner.Mine)
    assertEquals(of(Ownership.text(other)), Owner.Other(other))
    assertEquals(of(Ownership.text(os.root / "work" / "old")), Owner.Gone(os.root / "work" / "old"))
  }

  test("a comment without the prefix is somebody else's, and no comment is nobody's") {
    assertEquals(of("default administrative connection database"), Owner.Foreign("default administrative connection database"))
    assertEquals(of(Ownership.Prefix + "not a path"), Owner.Foreign(Ownership.Prefix + "not a path"))
    assertEquals(Ownership.of(None, me, exists), Owner.Nobody)
  }
}
