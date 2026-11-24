package app.tauri.capture

/**
 * T7 S5c pure input-device mapping (JVM-testable, no Android imports).
 *
 * The live list comes from `AudioManager.getDevices(GET_DEVICES_INPUTS)`
 * (see the FRecorder `AudioDeviceManager` idea, Apache-2.0, idea only, not
 * copied): each `AudioDeviceInfo` contributes its stable `id`, its `type`
 * bucket (`builtin`/`wired`/`usb`/`bluetooth`) and its product name. Only
 * microphone sources map; telephony, A2DP output and unknown types are
 * filtered. Duplicates (same id, or same type + case-folded name) collapse
 * keeping the first, and the built-in mic sorts first so the UI can
 * preselect it.
 *
 * Constants mirror `AudioManager`/`AudioDeviceInfo` so this file stays
 * import-free for JVM tests (pinned by `InputDevicesTest`).
 */
object InputDevices {
  const val TYPE_BUILTIN = "builtin"
  const val TYPE_WIRED = "wired"
  const val TYPE_USB = "usb"
  const val TYPE_BLUETOOTH = "bluetooth"

  const val DEVICE_UNKNOWN = 0
  const val DEVICE_WIRED_HEADSET = 3
  const val DEVICE_WIRED_HEADPHONES = 4
  const val DEVICE_BLUETOOTH_SCO = 7
  const val DEVICE_BLUETOOTH_A2DP = 8
  const val DEVICE_USB_DEVICE = 11
  const val DEVICE_USB_ACCESSORY = 12
  const val DEVICE_BUILTIN_MIC = 15
  const val DEVICE_TELEPHONY = 18
  const val DEVICE_USB_HEADSET = 22
  const val DEVICE_BLE_HEADSET = 26
  const val DEVICE_BLE_SPEAKER = 27

  /** One raw audio input as read from `AudioDeviceInfo`. */
  data class RawInput(val id: Int, val nativeType: Int, val productName: String?)

  /** One selectable input exposed to the UI. `id` is the stable device id. */
  data class InputDevice(val id: String, val type: String, val name: String)

  private val typeOrder = mapOf(
    TYPE_BUILTIN to 0,
    TYPE_WIRED to 1,
    TYPE_USB to 2,
    TYPE_BLUETOOTH to 3
  )

  /**
   * Bucket for an `AudioDeviceInfo` type, or null when it is not a
   * recordable microphone (telephony, output-only or unknown).
   */
  fun classify(nativeType: Int): String? = when (nativeType) {
    DEVICE_BUILTIN_MIC -> TYPE_BUILTIN
    DEVICE_WIRED_HEADSET -> TYPE_WIRED
    DEVICE_USB_DEVICE, DEVICE_USB_ACCESSORY, DEVICE_USB_HEADSET -> TYPE_USB
    DEVICE_BLUETOOTH_SCO, DEVICE_BLE_HEADSET -> TYPE_BLUETOOTH
    else -> null
  }

  /** Product name as-is, falling back to the type bucket when blank. */
  fun displayName(productName: String?, type: String): String {
    val trimmed = productName?.trim().orEmpty()
    return if (trimmed.isNotEmpty()) trimmed else type
  }

  /**
   * Map raw inputs to the UI list: filter non-mics, dedupe (same id, then
   * same type + case-folded name, first wins), built-in first (stable for
   * the rest by type order, then by first appearance).
   */
  fun map(devices: List<RawInput>): List<InputDevice> {
    val seenIds = mutableSetOf<Int>()
    val seenNames = mutableSetOf<String>()
    val out = mutableListOf<Pair<Int, InputDevice>>()
    for ((index, raw) in devices.withIndex()) {
      val bucket = classify(raw.nativeType) ?: continue
      if (!seenIds.add(raw.id)) continue
      val name = displayName(raw.productName, bucket)
      val nameKey = bucket + "\u0000" + name.lowercase()
      if (!seenNames.add(nameKey)) continue
      out.add(index to InputDevice(raw.id.toString(), bucket, name))
    }
    return out.sortedWith(
      compareBy<Pair<Int, InputDevice>> { typeOrder[it.second.type] ?: 99 }.thenBy { it.first }
    ).map { it.second }
  }

  /** Find a listed device by its string id, or null. */
  fun findById(devices: List<InputDevice>, id: String?): InputDevice? {
    if (id.isNullOrBlank()) return null
    return devices.firstOrNull { it.id == id }
  }

  /**
   * Id to pass to `MediaRecorder.setPreferredDevice` (API 28+), or null
   * when the built-in path applies: no selection, a built-in pick, or an
   * unknown (gone) device. Null means the plugin must NOT call
   * `setPreferredDevice` so a default start changes nothing.
   */
  fun preferredDeviceId(requestedId: String?, devices: List<InputDevice>): String? {
    val target = findById(devices, requestedId) ?: return null
    if (target.type == TYPE_BUILTIN) return null
    return target.id
  }

  /**
   * B1 permission gate (pure): ask BLUETOOTH_CONNECT only for a Bluetooth
   * pick without the grant and without a prior ask. A prior ask — granted
   * or denied, including "don't ask again" — never re-asks: the start
   * proceeds and a denial lands on the built-in mic with `inputFallback`.
   */
  fun shouldAskBluetoothPermission(
    isBluetoothPick: Boolean,
    granted: Boolean,
    permissionAsked: Boolean
  ): Boolean = isBluetoothPick && !granted && !permissionAsked

  /**
   * True when the UI must report `inputFallback`: the pick is gone, or a
   * Bluetooth SCO / communication-device route failed and the recorder
   * stays on the built-in mic. A null/builtin pick never falls back.
   */
  fun shouldFallback(
    requestedId: String?,
    devices: List<InputDevice>,
    bluetoothRouteOk: Boolean
  ): Boolean {
    if (requestedId.isNullOrBlank()) return false
    val target = findById(devices, requestedId) ?: return true
    if (target.type == TYPE_BUILTIN) return false
    if (target.type == TYPE_BLUETOOTH && !bluetoothRouteOk) return true
    return false
  }
}
