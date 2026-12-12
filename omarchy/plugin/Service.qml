import QtQuick
import Quickshell
import Quickshell.Io
import qs.Commons

// Lumina sharing state for the bar: everything comes from `lumina-host-agent share`,
// the same per-user service the Lumina desktop app controls, so the bar, the app and
// the terminal can never disagree about whether this computer is being shared.
Item {
  id: root

  property var settings: ({})

  property bool installed: false
  property bool running: false
  property bool serviceActive: false
  property bool nearbyEnabled: true
  property int viewers: 0
  property string videoState: ""
  property int port: 4433
  property string fingerprint: ""
  property string tailscaleIp: ""
  property string lanIp: ""
  property string lastError: ""
  property string actionStatus: ""
  property var updateState: ({ state: "unchecked", message: "Check for updates", automatic: false })
  property bool _updateActionBusy: false
  property bool _updateRequested: false
  readonly property bool updateBusy: updateProcess.running && _updateActionBusy
  // Prefer Lumina Sharing and fall back to the standalone viewer.
  property bool appInstalled: false

  // Pairing is on demand and forgotten on close: the link is a credential.
  property string pairLink: ""
  property var pairRows: []
  property bool pairing: false
  property bool pairingVisible: false
  property int _pairGeneration: 0
  property int _pairRequestGeneration: -1
  property double _pairRequestedAtMs: 0
  property double _pairExpiresAtMs: 0
  property double _pairValidUntilMs: 0

  // The device asking longest right now: {id, name, from, code, expiresMs}, or null.
  // `name` is self-reported by the device and never verified.
  property var asking: null
  // How many devices are waiting, including `asking`.
  property int askingCount: 0
  property string _answeredQuestionId: ""
  property var _answerQuestion: null
  readonly property bool actionBusy: actionProcess.running
  readonly property bool answerPending: _answerQuestion !== null
  signal answerSent()

  // Devices that can connect: [{id, name, pairedMs, lastUsedMs, lastAddress}], newest use first.
  property var devices: []
  property string forgettingId: ""
  readonly property alias devicesModel: pairedDevicesModel
  ListModel { id: pairedDevicesModel }
  property string _devicesOutput: ""

  // Optimistic switch, like Tailscale's: -1 follows the service, 0/1 while a
  // start or stop is still catching up.
  property int _desired: -1
  readonly property bool active: _desired === -1 ? (running || serviceActive) : (_desired === 1)
  readonly property bool busy: whichProcess.running || actionProcess.running

  readonly property string agent: String(setting("agent", "lumina-host-agent") || "lumina-host-agent")
  readonly property int refreshIntervalSec: intSetting("refreshIntervalSec", 10, 2, 600)
  readonly property string pluginBin: String(Qt.resolvedUrl("bin")).replace(/^file:\/\//, "")
  readonly property string tailscaleAddress: tailscaleIp !== "" ? tailscaleIp + ":" + port : ""
  readonly property string lanAddress: lanIp !== "" ? lanIp + ":" + port : ""
  readonly property string shortFingerprint: {
    // Same 64-bit human comparison as the app; TLS pins the complete fingerprint.
    var hex = String(fingerprint || "").replace(/[^0-9a-fA-F]/g, "").toUpperCase()
    if (hex.length < 16) return ""
    return hex.substr(0, 16).match(/.{4}/g).join(" ")
  }
  readonly property string summary: {
    if (!installed) return "Not installed"
    if (!active) return "Sharing is off"
    if (!running) return "Starting sharing…"
    if (viewers === 1) return "1 device is watching"
    if (viewers > 1) return viewers + " devices are watching"
    if (videoState === "failed") return "Sharing, but the screen can't be captured"
    return "Sharing · waiting for a device"
  }

  property string _statusOutput: ""
  property string _actionError: ""
  property string _pairOutput: ""
  property string _pairError: ""
  property string _addressOutput: ""

  function setting(name, fallback) {
    var value = settings ? settings[name] : undefined
    return value === undefined || value === null || value === "" ? fallback : value
  }

  function intSetting(name, fallback, min, max) {
    var n = parseInt(String(setting(name, fallback)), 10)
    if (!isFinite(n)) n = fallback
    return Math.max(min, Math.min(max, n))
  }

  function refresh() {
    if (!installed) {
      if (!whichProcess.running) {
        whichProcess.command = ["bash", "-c", "command -v " + Util.shellQuote(agent)]
        whichProcess.running = true
      }
      return
    }
    refreshStatus()
    // The device query also revokes expired unused pairing credentials, even
    // while the panel is closed. Addresses and update status are panel-only.
    if (!devicesProcess.running) {
      _devicesOutput = ""
      devicesProcess.command = [agent, "share", "devices", "--json"]
      devicesProcess.running = true
    }
    if (!pairingVisible) return
    if (!addressProcess.running) {
      _addressOutput = ""
      addressProcess.command = [pluginBin + "/lumina-addresses"]
      addressProcess.running = true
    }
    if (!updateProcess.running) runUpdate("status")
  }

  function refreshStatus() {
    if (!installed || statusProcess.running) return
    _statusOutput = ""
    statusProcess.command = [agent, "share", "status"]
    statusProcess.running = true
  }

  // A device that gives up asking leaves within a second, not at the next full refresh.
  Timer {
    interval: 1000
    running: root.asking !== null
    repeat: true
    onTriggered: root.refreshStatus()
  }

  function runUpdate(command, value) {
    if (updateProcess.running) return
    var arguments = ["lumina-update", command]
    if (value) arguments.push(value)
    _updateActionBusy = command !== "status"
    updateProcess.command = arguments
    updateProcess.running = true
  }

  function finishUpdate(exitCode, output) {
    try {
      var state = JSON.parse(String(output || "").trim())
      if (!state || !state.state) throw new Error("Invalid update status")
      if (exitCode !== 0 || state.state === "error") {
        if (_updateActionBusy) lastError = String(state.message || "Couldn’t check updates. Try again.")
      } else if (JSON.stringify(updateState) !== JSON.stringify(state)) {
        updateState = state
      }
    } catch (e) {
      // A failed background read must not make an existing update row vanish.
      if (_updateActionBusy) lastError = "Couldn’t check updates. Try again."
    }
    _updateActionBusy = false
    if (_updateRequested) {
      _updateRequested = false
      Qt.callLater(function() { root.update() })
    }
  }

  function update() {
    if (updateProcess.running) {
      if (!_updateActionBusy) _updateRequested = true
      return
    }
    var state = String(updateState.state || "")
    runUpdate(state === "available" || state === "downloaded" ? "apply" : state === "waiting" ? "cancel" : "check")
  }

  function parseDevices(text) {
    try {
      var list = JSON.parse(String(text || "").trim() || "[]")
      if (!Array.isArray(list)) throw new Error("Expected devices")
      if (forgettingId !== "" && !list.some(function(device) { return device.id === forgettingId })) forgettingId = ""
      if (JSON.stringify(devices) === JSON.stringify(list)) return
      for (var i = 0; i < list.length; i++) {
        var device = list[i]
        var row = { deviceId: String(device.id), deviceName: String(device.name || "A device"),
          lastUsedMs: device.lastUsedMs === null ? 0
            : typeof device.lastUsedMs === "number" && Number.isFinite(device.lastUsedMs) && device.lastUsedMs >= 0 ? device.lastUsedMs : -1,
          lastAddress: String(device.lastAddress || "") }
        var existing = -1
        for (var j = i; j < pairedDevicesModel.count; j++) {
          if (pairedDevicesModel.get(j).deviceId === row.deviceId) { existing = j; break }
        }
        if (existing === -1) pairedDevicesModel.insert(i, row)
        else {
          if (existing !== i) pairedDevicesModel.move(existing, i, 1)
          for (var key in row) {
            if (pairedDevicesModel.get(i)[key] !== row[key]) pairedDevicesModel.setProperty(i, key, row[key])
          }
        }
      }
      if (pairedDevicesModel.count > list.length) pairedDevicesModel.remove(list.length, pairedDevicesModel.count - list.length)
      devices = list
    } catch (e) {
      lastError = "Couldn’t refresh paired devices"
    }
  }

  // Answers the current device request.
  // Anything but decline pairs it for good, with only the chosen permissions.
  function answer(grant) {
    if (!installed || !asking || actionProcess.running) return
    if (["decline", "view", "control", "control_with_files"].indexOf(grant) < 0) return
    var question = asking
    var answerWord = grant === "control_with_files" ? "files" : grant
    if (!runAction([agent, "share", "answer", answerWord, "--request-id", question.id], grant !== "decline" ? "Letting " + question.name + " in…" : "")) return
    _answerQuestion = question
    _answeredQuestionId = question.id
    asking = null
  }

  // Ends its open session too; the host checks trust every few seconds.
  function forget(id) {
    if (!installed || String(id || "") === "") return
    if (runAction([agent, "share", "forget", String(id)], "")) forgettingId = String(id)
  }

  function lastUsedLabel(device) {
    if (!device || device.lastUsedMs === undefined) return "Last use unavailable"
    var ms = Number(device.lastUsedMs)
    if (!Number.isFinite(ms) || ms < 0) return "Last use unavailable"
    if (ms === 0) return "Hasn’t connected yet"
    var minutes = Math.floor((Date.now() - ms) / 60000)
    var when = minutes < 1 ? "just now"
      : minutes < 60 ? minutes + " min ago"
      : minutes < 1440 ? Math.floor(minutes / 60) + " h ago"
      : Math.floor(minutes / 1440) + (Math.floor(minutes / 1440) === 1 ? " day ago" : " days ago")
    // The address it came from would be cut off in a row this narrow, so it is left out.
    return "Last used " + when
  }

  function parseStatus(text) {
    try {
      var status = JSON.parse(String(text || "").trim() || "{}")
      serviceActive = status.serviceActive === true
      running = status.running === true
      nearbyEnabled = status.nearbyEnabled !== false
      viewers = Number(status.viewers || 0)
      videoState = String(status.videoState || "")
      if (status.port) port = Number(status.port)
      fingerprint = String(status.fingerprint || "")
      var question = status.asking && status.asking.id ? status.asking : null
      var nextQuestion = question && question.id !== _answeredQuestionId ? question : null
      if (JSON.stringify(asking) !== JSON.stringify(nextQuestion)) asking = nextQuestion
      askingCount = question ? Math.max(1, Number(status.askingCount || 1)) : 0
      lastError = ""
    } catch (e) {
      lastError = "Couldn’t read Lumina’s status"
    }
    if (_desired !== -1 && (_desired === 1) === (running || serviceActive)) _desired = -1
    if (!running) clearPairing()
  }

  function parseAddresses(text) {
    var ts = ""
    var lan = ""
    var lines = String(text || "").split("\n")
    for (var i = 0; i < lines.length; i++) {
      var parts = lines[i].split("\t")
      if (parts[0] === "tailscale") ts = parts[1] || ""
      else if (parts[0] === "lan") lan = parts[1] || ""
    }
    tailscaleIp = ts
    lanIp = lan
  }

  function runAction(args, status) {
    if (actionProcess.running) return false
    _actionError = ""
    actionStatus = status || ""
    actionProcess.command = args
    actionProcess.running = true
    return true
  }

  function start() {
    if (!installed || !runAction([agent, "share", "start"], "Starting…")) return
    _desired = 1
  }

  function stop() {
    if (!installed || !runAction([agent, "share", "stop"], "")) return
    _desired = 0
    clearPairing()
  }

  function toggleSharing() {
    if (active) stop()
    else start()
  }

  // Nearby can only change while stopped, so a running share restarts around it.
  function setNearby(on) {
    if (!installed || actionProcess.running) return
    var value = on ? "on" : "off"
    nearbyEnabled = on
    if (running) {
      var a = Util.shellQuote(agent)
      runAction(["bash", "-c", a + " share stop && " + a + " share nearby " + value + " && " + a + " share start"], "Restarting sharing…")
    } else {
      runAction([agent, "share", "nearby", value], "")
    }
  }

  function pair(keepCurrent) {
    if (!pairingVisible || !active || !running || asking || answerPending || pairProcess.running) return
    if (!keepCurrent) clearPairing()
    _pairRequestGeneration = _pairGeneration
    _pairRequestedAtMs = Date.now()
    _pairOutput = ""
    _pairError = ""
    pairing = true
    pairProcess.command = [pluginBin + "/lumina-pair-qr", agent]
    pairProcess.running = true
  }

  function ensurePairing() {
    if (pairLink === "" && !pairing) pair()
  }

  // Renew one minute before the ten-minute host expiry. Keep the old code
  // visible during renewal, but never past its conservative expiry deadline.
  function expirePairing() {
    var now = Date.now()
    if (_pairValidUntilMs > 0 && now >= _pairValidUntilMs) {
      clearPairing()
      ensurePairing()
    } else if (_pairExpiresAtMs > 0 && now >= _pairExpiresAtMs && !pairing && !pairProcess.running) {
      pair(true)
    }
  }

  function finishPairing(exitCode, output, error) {
    pairing = false
    if (_pairRequestGeneration !== _pairGeneration || !pairingVisible || !active || !running || asking || answerPending) {
      Qt.callLater(function() { root.ensurePairing() })
      return
    }
    if (exitCode === 0) {
      parsePair(output)
      _pairExpiresAtMs = _pairRequestedAtMs + 9 * 60 * 1000
      _pairValidUntilMs = _pairRequestedAtMs + 10 * 60 * 1000
      expirePairing()
    } else if (pairLink !== "" && Date.now() < _pairValidUntilMs) {
      // A temporary failure does not make the old, still-valid code disappear.
      _pairExpiresAtMs = Math.min(Date.now() + 15000, _pairValidUntilMs)
    } else {
      clearPairing()
      var message = String(error || "").trim().split("\n").pop()
      lastError = message.replace(/^Error:\s*/, "") || "Couldn’t make a pairing code"
    }
  }

  function parsePair(text) {
    var lines = String(text || "").split("\n")
    var rows = []
    var link = ""
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i]
      if (line.indexOf("link\t") === 0) link = line.substr(5)
      else if (/^[01]+$/.test(line)) rows.push(line)
    }
    pairLink = link
    pairRows = rows
  }

  function clearPairing() {
    _pairGeneration += 1
    pairLink = ""
    if (pairRows.length > 0) pairRows = []
    pairing = false
    _pairExpiresAtMs = 0
    _pairValidUntilMs = 0
  }

  onRunningChanged: ensurePairing()
  onActiveChanged: ensurePairing()
  onAskingChanged: {
    if (asking) clearPairing()
    else ensurePairing()
  }
  onAnswerPendingChanged: ensurePairing()
  onPairingVisibleChanged: {
    if (pairingVisible) ensurePairing()
    else clearPairing()
  }

  property string copied: ""
  function copy(value) {
    if (!value || clipboard.running || !pairingVisible || !active || asking) return
    copied = ""
    clipboard.kind = value === pairLink ? "link" : "address"
    clipboard.pending = value
    clipboard.stdinEnabled = true
    clipboard.running = true
  }

  Timer { id: copyFeedback; interval: 1800; onTriggered: root.copied = "" }

  // Keep the invitation out of command-line arguments.
  Process {
    id: clipboard
    property string pending: ""
    property string kind: ""
    command: ["bash", "-c", "exec wl-copy"]
    onStarted: {
      write(pending)
      pending = ""
      stdinEnabled = false
    }
    onExited: function(exitCode) {
      pending = ""
      if (exitCode !== 0) root.lastError = "Couldn’t copy. Check that wl-copy is installed."
      else {
        root.copied = kind
        copyFeedback.restart()
      }
    }
  }

  function openApp() {
    Quickshell.execDetached(["bash", "-c", "if command -v lumina-omarchy-desktop >/dev/null; then exec uwsm-app -- lumina-omarchy-desktop; else exec uwsm-app -- lumina; fi"])
  }

  Component.onCompleted: { refresh(); appProcess.running = true }

  Process {
    id: appProcess
    running: false
    command: ["bash", "-c", "command -v lumina-omarchy-desktop || command -v lumina"]
    onExited: function(exitCode) { root.appInstalled = exitCode === 0 }
  }

  Timer {
    interval: root.refreshIntervalSec * 1000
    running: true
    repeat: true
    onTriggered: root.refresh()
  }

  Timer {
    interval: 1000
    running: root.pairingVisible && root._pairExpiresAtMs > 0
    repeat: true
    onTriggered: root.expirePairing()
  }

  Process {
    id: updateProcess
    running: false
    command: []
    stdout: StdioCollector { id: updateStdout; waitForEnd: true }
    onExited: function(exitCode) { root.finishUpdate(exitCode, updateStdout.text) }
  }

  Process {
    id: whichProcess
    running: false
    command: []
    onExited: function(exitCode) {
      root.installed = exitCode === 0
      if (root.installed) root.refresh()
      else root.running = false
    }
  }

  Process {
    id: statusProcess
    running: false
    command: []
    stdout: StdioCollector { id: statusStdout; waitForEnd: true; onStreamFinished: root._statusOutput = text }
    onExited: function(exitCode) {
      if (exitCode === 0) root.parseStatus(String(statusStdout.text || root._statusOutput || ""))
      else root.lastError = "Couldn’t reach Lumina’s sharing service"
    }
  }

  Process {
    id: addressProcess
    running: false
    command: []
    stdout: StdioCollector { id: addressStdout; waitForEnd: true; onStreamFinished: root._addressOutput = text }
    onExited: root.parseAddresses(String(addressStdout.text || root._addressOutput || ""))
  }

  Process {
    id: devicesProcess
    running: false
    command: []
    stdout: StdioCollector { id: devicesStdout; waitForEnd: true; onStreamFinished: root._devicesOutput = text }
    onExited: function(exitCode) {
      if (exitCode === 0) root.parseDevices(String(devicesStdout.text || root._devicesOutput || ""))
    }
  }

  Process {
    id: actionProcess
    running: false
    command: []
    stderr: StdioCollector { id: actionStderr; waitForEnd: true; onStreamFinished: root._actionError = text }
    onExited: function(exitCode) {
      root.actionStatus = ""
      var answered = root._answerQuestion !== null
      var forgetting = root.forgettingId !== ""
      if (exitCode !== 0) {
        root.forgettingId = ""
        if (root._answerQuestion) {
          root._answeredQuestionId = ""
          root.asking = root._answerQuestion
        }
        root._desired = -1
        var message = String(actionStderr.text || root._actionError || "").trim().split("\n").pop()
        root.lastError = message.replace(/^Error:\s*/, "") || "That didn’t work. Try again."
      }
      root._answerQuestion = null
      if (answered && exitCode === 0) root.answerSent()
      // Discard an older in-flight list so this refresh reads the completed removal.
      if (forgetting) devicesProcess.running = false
      root.refresh()
    }
  }

  Process {
    id: pairProcess
    running: false
    command: []
    stdout: StdioCollector { id: pairStdout; waitForEnd: true; onStreamFinished: root._pairOutput = text }
    stderr: StdioCollector { id: pairStderr; waitForEnd: true; onStreamFinished: root._pairError = text }
    onExited: function(exitCode) {
      root.finishPairing(exitCode, String(pairStdout.text || root._pairOutput || ""), String(pairStderr.text || root._pairError || ""))
    }
  }
}
