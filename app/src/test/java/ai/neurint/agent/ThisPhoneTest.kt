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

  @Test fun countsOnlyWhatEveryCoreCanDo() {
    assertEquals(setOf("fp", "asimddp"), ThisPhone.features("processor\t: 0\nFeatures\t: fp asimddp i8mm\n\nprocessor\t: 1\nFeatures\t: fp asimddp\n"))
    assertEquals(emptySet<String>(), ThisPhone.features("nothing here"))
  }
}
