package ai.neurint.agent

import ai.neurint.agent.data.*
import org.junit.Assert.*
import org.junit.Test

class ThisPhoneTest {
  private val good = setOf("i8mm", "asimddp", "asimdhp", "sve")
  private val fast = Models.offers.first { it.chip != null }
  private val standard = Models.offers[1]
  private val small = Models.offers.minBy { it.bytes }
  private fun phone(chip: String, features: Set<String>, gigabytes: Double) = ThisPhone(chip, features, (gigabytes * 1e9).toLong())

  @Test fun offersWhatFits() {
    val same = phone(fast.chip!!, good, 16.0)
    assertTrue(Models.offers.all { same.fit(it) is Fit.Yes })
    val other = phone("SM8850", good, 15.4)
    assertTrue(other.fit(fast) is Fit.Maybe && fast.chip!! in other.fit(fast).note); assertTrue(other.fit(standard) is Fit.Yes)
    val twelve = phone("SM8750", good, 11.6)
    assertTrue(twelve.fit(fast) is Fit.No && twelve.fit(standard) is Fit.No && twelve.fit(small) is Fit.Yes); assertTrue("16 GB" in twelve.fit(fast).note && "12 GB" in twelve.fit(fast).note)
    val old = phone("Old", good - "i8mm", 11.6)
    assertTrue(Models.offers.all { old.fit(it) is Fit.No }); assertFalse(phone("", emptySet(), 16.0).runsEngine)
  }

  @Test fun tellsWhichOnlyChat() { for (o in Models.offers) assertEquals(o.name, Models.chatOnly(o.bytes), "Chat only" in o.about) }

  @Test fun measuresDownloads() {
    val p = Pace()
    assertEquals(0, p.at(0, 0)); assertEquals(0, p.at(1000, 5_000_000)); assertEquals(5_000_000, p.at(2000, 10_000_000))
    for (i in 3..30L) p.at(i * 1000, 10_000_000 + (i - 2) * 1_000_000); assertEquals(1_000_000, p.at(31_000, 39_000_000))
    assertEquals(0, p.at(32_000, 0)) // started again
    assertEquals(961_318_368L / 14_300_000, Arriving("m", 600_000_000, 1_561_318_368, speed = 14_300_000).secondsLeft)
    assertEquals("less than a minute left", left(59)); assertEquals("9 min left", left(551)); assertEquals("2 h left", left(7000))
  }

  @Test fun countsOnlyWhatEveryCoreCanDo() {
    assertEquals(setOf("fp", "asimddp"), ThisPhone.features("processor\t: 0\nFeatures\t: fp asimddp i8mm\n\nprocessor\t: 1\nFeatures\t: fp asimddp\n"))
    assertEquals(emptySet<String>(), ThisPhone.features("nothing here"))
  }
}
