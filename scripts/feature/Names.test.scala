package feature

class NamesSuite extends munit.FunSuite {
  test("a slug keeps lower-case letters and digits") {
    assertEquals(Names.slug("feat/Invoices-2"), "feat_invoices_2")
    assertEquals(Names.slug("feat/Überprüfung-2"), "feat_berpr_fung_2")
    assertEquals(Names.slug("功能"), "")
  }

  test("a database is named after the project's and the slug") {
    assertEquals(Names.database("Wine-Cellar", "invoices"), "Wine-Cellar_invoices")
  }

  test("a long name is cut to 63 bytes, and two long names stay different") {
    val long       = "a" * 70
    val List(x, y) = List(long + "x", long + "y").map(Names.database("shop", _))
    assertEquals((x.length, y.length), (63, 63))
    assertNotEquals(x, y)
    assertEquals(x, Names.database("shop", long + "x"))
    assertEquals(Names.database("shop", "b" * 58), "shop_" + "b" * 58)
  }
}
