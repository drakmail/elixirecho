import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import "qml"

ApplicationWindow {
    id: win
    objectName: "window"
    width: 1200
    height: 840
    minimumWidth: 340
    minimumHeight: 440
    visible: true
    title: backend.chat.name ? backend.chat.name + " · Echo" : "Echo"
    color: look.colors.bg
    font.family: "Figtree Light"
    Material.theme: look.dark ? Material.Dark : Material.Light
    Material.accent: look.colors.primary
    LayoutMirroring.enabled: translator.rtl
    LayoutMirroring.childrenInherit: true

    readonly property bool wide: width >= 900
    readonly property bool started: backend.ready && !backend.locked && !!backend.profile.name
    readonly property string torStatus: backend.torProgress === -2 ? qsTr("Offline · Tor only")
        : backend.torProgress === -1 ? qsTr("Tor unavailable · Retrying")
        : backend.torProgress < 100 ? qsTr("Starting Tor · %1%").arg(backend.torProgress)
        : backend.online ? qsTr("Connected via Tor")
        : !backend.relayTotal ? qsTr("Tor ready")
        : backend.relaysRetrying ? qsTr("Tor · Retrying relays…") : qsTr("Tor · Connecting…")
    readonly property var prefs: backend.profile.preferences || ({})
    property string page: "home"
    property var trail: []
    property string section: "home"
    property var contextData: ({})
    property string dialog: ""
    property var details: ({})
    property string startupError: ""
    property string query: ""
    property string pendingShare: ""
    property string jump: ""
    property var drafts: ({})
    signal respond(var message, bool edit)
    signal insertEmoji(string symbol)
    signal scheduleRequested()
    property bool foreground: active
    function toast(text) {
        snackText.text = text
        snack.visible = true
        hide.restart()
    }
    function go(next, args) {
        if (page !== next)
            trail = trail.concat([{page: page, args: contextData}])
        contextData = args || {}
        page = next
    }
    function tab(next) {
        trail = []
        query = ""
        section = next
        page = next
        contextData = {}
        backend.select("")
    }
    function openChat(id,uid) {
        dialog = ""
        query = ""
        trail = []
        contextData = {}
        section = "home"
        backend.select(id)
        page = "chat"
        jump = uid || ""
        readIfVisible()
    }
    function show(type,args) {
        details = args || {}
        dialog = type
    }
    function back() {
        if (backend.calls.active) {
            return
        } else if (dialog) {
            if (dialog === "accept") backend.run("dismiss")
            dialog = ""
        } else if (trail.length > 0) {
            const old = trail[trail.length-1]
            trail = trail.slice(0,-1)
            page = old.page
            contextData = old.args
        } else if (page !== "home") {
            tab("home")
        }
    }
    function readIfVisible() {
        if (foreground && page === "chat" && !dialog && !backend.calls.active && backend.chat.unread > 0 && !readTimer.running)
            readTimer.restart()
    }
    function beginWrite() {
        if (started && !dialog) {
            query = ""
            go("write")
        }
    }
    onForegroundChanged: readIfVisible()
    onPageChanged: readIfVisible()
    onDialogChanged: readIfVisible()
    Timer {
        id: readTimer
        interval: 280
        onTriggered: if (win.foreground && win.page === "chat" && !win.dialog && !backend.calls.active && backend.chat.unread > 0) backend.run("read")
    }
    Connections {
        target: backend.calls
        function onChanged() {
            if (backend.calls.active) {
                if (win.dialog === "accept") backend.run("dismiss")
                win.dialog = ""
            } else win.readIfVisible()
        }
        function onEnded(reason) {
            if (reason === "failed") win.toast(qsTr("The call could not connect."))
            if (reason === "media") win.toast(qsTr("Check access to your microphone and camera."))
            if (reason === "busy") win.toast(qsTr("Already on another call"))
            if (reason === "declined") win.toast(qsTr("Call declined"))
            if (reason === "noAnswer") win.toast(qsTr("No answer"))
            if (reason === "elsewhere") win.toast(qsTr("Answered on another device"))
        }
    }
    Connections {
        target: backend
        function onNotificationOpened(id) {
            if (win.started && !backend.calls.active) win.openChat(id)
            win.showNormal()
            win.requestActivate()
        }
        function onChanged() {
            if (backend.locked) {
                snack.visible = false
                snackText.text = ""
                win.dialog = ""
                win.details = {}
                win.drafts = {}
                win.tab("home")
            } else if (win.dialog === "torLog" && !backend.torOnly) {
                win.dialog = ""
            } else if (win.details.uid && win.details.type === "post" && win.dialog) {
                const post = backend.posts.find(p => p.chat === win.details.chat && p.uid === win.details.uid)
                if (!post) { win.dialog = ""; win.details = {} }
                else win.details = win.details.replyId ? Object.assign({},post,{replyId:win.details.replyId}) : post
            } else if (win.details.uid && ["message","remove","payment","location","attachment"].includes(win.dialog)) {
                const current = backend.messages.item(win.details.uid)
                if (!current.uid || current.deleted) {
                    win.dialog = ""
                    win.details = {}
                } else win.details = current
            }
            win.readIfVisible()
        }
        function onError(operation,text) {
            if (!backend.ready && operation === "start")
                win.startupError = text
            else
                win.toast(text)
        }
        function onFileChosen(name,size,caption) { win.show("upload",{name:name,size:size,caption:caption}) }
        function onDone(action,result) {
            switch (action) {
            case "upload": win.dialog = ""; break
            case "download": win.dialog = ""; win.toast(qsTr("File saved")); break
            case "start": win.startupError = ""; break
            case "profile": win.tab("home"); break
            case "link": win.dialog = ""; win.go("link",{device:result}); break
            case "confirmDevice": win.dialog = ""; break
            case "unlink": win.dialog = ""; win.back(); break
            case "shareContacts": win.dialog = ""; win.toast(qsTr("Address book queued")); break
            case "inspect": if (result) win.openChat(result); else win.show("accept"); break
            case "invite":
                win.openChat(result)
                if (win.pendingShare && win.pendingShare !== "show") {
                    const how = win.pendingShare
                    backend.share(how, backend.chat.invite, how === "email" ? backend.chat.prefs.email : backend.chat.prefs.phone)
                    if (how === "copy") win.toast(qsTr("Link copied"))
                } else win.show("share")
                win.pendingShare = ""
                break
            case "accept":
            case "privateInvite":
            case "forward":
            case "group":
                win.openChat(result)
                if (action === "group" && win.pendingShare === "groupLink") {
                    win.pendingShare = ""
                    backend.run("groupLink",{approve: true})
                }
                break
            case "groupLink": win.show("share"); break
            case "forget": win.dialog = ""; win.tab("home"); break
            case "contact":
            case "deleteContact": win.dialog = ""; win.tab("contacts"); break
            case "password": win.dialog = ""; win.toast(qsTr("Passphrase updated")); break
            case "post": win.dialog = ""; win.tab("posts"); break
            case "sharePost": win.dialog = ""; win.toast(qsTr("Post shared")); break
            case "control":
            case "pay":
            case "location":
            case "rename":
            case "groupPicture":
            case "poll":
            case "removeMember":
            case "leaveGroup":
            case "handOver":
            case "schedule":
            case "strict":
            case "inviteToGroup": win.dialog = ""; break
            }
        }
    }
    EButton {
        id: liveLocation
        objectName: "stopSharing"
        visible: !!backend.location.sharing && !backend.locked
        width: parent.width
        rounding: 0
        buttonHeight: 40
        glyph: "map-pin"
        text: qsTr("Live location · Stop sharing")
        kind: "primary"
        onClicked: backend.location.stop()
    }
    Loader {
        id: scene
        enabled: !backend.calls.active && !win.dialog
        anchors.fill: parent
        anchors.topMargin: liveLocation.visible ? liveLocation.height : 0
        source: !backend.ready ? "" : backend.locked ? "qml/Unlock.qml"
              : backend.profile.chooseConnection ? "qml/ConnectionSetup.qml"
              : !win.started && win.page !== "link" ? "qml/Welcome.qml" : "qml/Workspace.qml"
    }
    Column {
        visible: !backend.ready
        anchors.centerIn: parent
        spacing: 16
        width: Math.min(400, win.width-40)
        BusyIndicator { running: parent.visible && !win.startupError; anchors.horizontalCenter: parent.horizontalCenter }
        EText { width: parent.width; text: win.startupError; horizontalAlignment: Text.AlignHCenter }
        EButton {
            visible: win.startupError !== ""
            anchors.horizontalCenter: parent.horizontalCenter
            text: qsTr("Try again")
            onClicked: { win.startupError = ""; backend.unlock("") }
        }
    }
    Loader {
        anchors.fill: parent
        active: !!win.dialog
        source: "qml/Overlays.qml"
    }
    Loader {
        anchors.fill: parent
        active: backend.calls.active
        source: "qml/CallView.qml"
        onLoaded: (item as Item).forceActiveFocus()
    }
    Rectangle {
        id: snack
        parent: Overlay.overlay
        z: 100
        visible: false
        radius: 16
        width: Math.min(win.width-32, snackText.implicitWidth+40)
        height: snackText.height + 22
        anchors.bottom: parent.bottom
        anchors.bottomMargin: !win.dialog && ["home","contacts","posts","chat"].includes(win.page)
                              ? Math.max(84,76*look.scale) : 28
        anchors.horizontalCenter: parent.horizontalCenter
        color: look.colors.text
        EText { id: snackText; anchors.centerIn: parent; width: parent.width-40; px: 15; color: look.colors.bg }
        Timer { id: hide; interval: 3700; onTriggered: snack.visible = false }
    }
    Shortcut { sequence: "Ctrl+Q"; onActivated: Qt.quit() }
    Shortcut { sequence: "Ctrl+W"; onActivated: win.close() }
    Shortcut { sequence: "Esc"; onActivated: win.back() }
    readonly property bool canNavigate: started && !backend.calls.active && !dialog
    Shortcut { sequence: "F1"; enabled: !backend.calls.active; onActivated: win.show("help") }
    Shortcut { sequence: "Ctrl+?"; enabled: !backend.calls.active; onActivated: win.show("help") }
    Shortcut { sequence: "Ctrl+N"; enabled: win.canNavigate; onActivated: win.beginWrite() }
    Shortcut { sequence: "Ctrl+O"; enabled: win.canNavigate; onActivated: win.show("scan") }
    Shortcut { sequence: "Ctrl+F"; enabled: win.canNavigate; onActivated: win.show("search") }
    Shortcut { sequence: "Ctrl+,"; enabled: win.canNavigate; onActivated: win.go("settings") }
    Shortcut { sequence: "Ctrl+L"; enabled: !!backend.profile.protected; onActivated: backend.lock() }
    Shortcut { sequence: "Ctrl+1"; enabled: win.canNavigate; onActivated: win.tab("home") }
    Shortcut { sequence: "Ctrl+2"; enabled: win.canNavigate; onActivated: win.tab("contacts") }
    Shortcut { sequence: "Ctrl+3"; enabled: win.canNavigate; onActivated: win.tab("posts") }
}
