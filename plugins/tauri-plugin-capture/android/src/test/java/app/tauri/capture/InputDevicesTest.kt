package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T7 S5c pure input-device mapping (JVM, no Android imports).
 *
 * Lists from `AudioManager.getDevices(GET_DEVICES_INPUTS)`: duplicates and
 * telephony filtered, built-in first. A null selection keeps the built-in
 * path with no `setPreferredDevice` call.
 */
class InputDevicesTest {

  @Test
  fun `classify maps mic sources, filters telephony and outputs`() {
    assertEquals(InputDevices.TYPE_BUILTIN, InputDevices.classify(InputDevices.DEVICE_BUILTIN_MIC))
    assertEquals(InputDevices.TYPE_WIRED, InputDevices.classify(InputDevices.DEVICE_WIRED_HEADSET))
    assertEquals(InputDevices.TYPE_USB, InputDevices.classify(InputDevices.DEVICE_USB_DEVICE))
    assertEquals(InputDevices.TYPE_USB, InputDevices.classify(InputDevices.DEVICE_USB_ACCESSORY))
    assertEquals(InputDevices.TYPE_USB, InputDevices.classify(InputDevices.DEVICE_USB_HEADSET))
    assertEquals(
      InputDevices.TYPE_BLUETOOTH,
      InputDevices.classify(InputDevices.DEVICE_BLUETOOTH_SCO)
    )
    assertEquals(
      InputDevices.TYPE_BLUETOOTH,
      InputDevices.classify(InputDevices.DEVICE_BLE_HEADSET)
    )
    // Telephony, A2DP output and unknown never become inputs.
    assertNull(InputDevices.classify(InputDevices.DEVICE_TELEPHONY))
    assertNull(InputDevices.classify(InputDevices.DEVICE_BLUETOOTH_A2DP))
    assertNull(InputDevices.classify(InputDevices.DEVICE_UNKNOWN))
  }

  @Test
  fun `map filters telephony, dedupes and puts builtin first`() {
    val raw = listOf(
      InputDevices.RawInput(10, InputDevices.DEVICE_BLUETOOTH_SCO, "BT Headset"),
      InputDevices.RawInput(3, InputDevices.DEVICE_TELEPHONY, "Telephony"),
      InputDevices.RawInput(1, InputDevices.DEVICE_BUILTIN_MIC, "Built-in"),
      InputDevices.RawInput(11, InputDevices.DEVICE_BLUETOOTH_SCO, "BT Headset"),
      InputDevices.RawInput(5, InputDevices.DEVICE_WIRED_HEADSET, "Wired"),
      InputDevices.RawInput(5, InputDevices.DEVICE_WIRED_HEADSET, "Wired")
    )
    val mapped = InputDevices.map(raw)
    // Telephony gone, duplicate name + duplicate id gone.
    assertTrue(mapped.none { it.name == "Telephony" })
    assertEquals(3, mapped.size)
    // Built-in first, then stable type order.
    assertEquals(InputDevices.TYPE_BUILTIN, mapped[0].type)
    assertEquals(InputDevices.TYPE_WIRED, mapped[1].type)
    assertEquals(InputDevices.TYPE_BLUETOOTH, mapped[2].type)
    assertEquals("1", mapped[0].id)
  }

  @Test
  fun `no selection keeps the builtin path with no preferred device`() {
    val devices = listOf(
      InputDevices.InputDevice("1", InputDevices.TYPE_BUILTIN, "Built-in"),
      InputDevices.InputDevice("5", InputDevices.TYPE_WIRED, "Wired")
    )
    // Null, blank and builtin never route through setPreferredDevice.
    assertNull(InputDevices.preferredDeviceId(null, devices))
    assertNull(InputDevices.preferredDeviceId("", devices))
    assertNull(InputDevices.preferredDeviceId("1", devices))
    // Unknown ids fall back to builtin, also with no preferred device.
    assertNull(InputDevices.preferredDeviceId("999", devices))
    // An external pick returns its id for setPreferredDevice.
    assertEquals("5", InputDevices.preferredDeviceId("5", devices))
  }

  @Test
  fun `fallback when the pick is gone or the bt route fails`() {
    val devices = listOf(
      InputDevices.InputDevice("1", InputDevices.TYPE_BUILTIN, "Built-in"),
      InputDevices.InputDevice("10", InputDevices.TYPE_BLUETOOTH, "BT")
    )
    assertFalse(InputDevices.shouldFallback(null, devices, true))
    assertFalse(InputDevices.shouldFallback("1", devices, true))
    assertFalse(InputDevices.shouldFallback("10", devices, true))
    // Gone device and failed SCO/communication route fall back.
    assertTrue(InputDevices.shouldFallback("999", devices, true))
    assertTrue(InputDevices.shouldFallback("10", devices, false))
    // A failed route on builtin never reports a fallback.
    assertFalse(InputDevices.shouldFallback("1", devices, false))
  }

  @Test
  fun `bluetooth permission asks once, denial proceeds`() {
    // Ask only for a BT pick without the grant and without a prior ask.
    assertTrue(
      InputDevices.shouldAskBluetoothPermission(
        isBluetoothPick = true, granted = false, permissionAsked = false
      )
    )
    // A prior ask (even denied, even "don't ask again") never re-asks:
    // the start proceeds and the status reports the builtin fallback.
    assertFalse(
      InputDevices.shouldAskBluetoothPermission(
        isBluetoothPick = true, granted = false, permissionAsked = true
      )
    )
    assertFalse(
      InputDevices.shouldAskBluetoothPermission(
        isBluetoothPick = false, granted = false, permissionAsked = false
      )
    )
    assertFalse(
      InputDevices.shouldAskBluetoothPermission(
        isBluetoothPick = true, granted = true, permissionAsked = false
      )
    )
  }

  @Test
  fun `own sco mode is not an interruption`() {
    // Our own Bluetooth SCO parks the mode in IN_COMMUNICATION: while our
    // BT session is active that mode must not auto-pause, refuse a resume
    // or read as an ongoing call. A real call (IN_CALL) still does.
    assertFalse(
      InterruptionDetector.isModeInterrupted(
        InterruptionDetector.MODE_IN_COMMUNICATION,
        ownScoActive = true
      )
    )
    assertTrue(
      InterruptionDetector.isModeInterrupted(
        InterruptionDetector.MODE_IN_CALL,
        ownScoActive = true
      )
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_RECORDING,
        InterruptionDetector.MODE_IN_COMMUNICATION,
        clientSilenced = false,
        focusLost = false,
        ownScoActive = true
      )
    )
    assertFalse(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_IN_COMMUNICATION,
        clientSilenced = false,
        focusLost = false,
        ownScoActive = true
      )
    )
    assertTrue(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_IN_COMMUNICATION,
        clientSilenced = false,
        focusLost = false,
        ownScoActive = true
      )
    )
  }
}
