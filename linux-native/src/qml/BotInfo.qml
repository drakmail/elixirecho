import QtQuick

Column {
    id: box
    property var info: ({})
    property bool group: false
    property bool paused: false
    readonly property string host: info?.domain || ""
    readonly property string key: info?.fingerprint || ""
    readonly property string check: backend.botChecks[host+"/"+key] || ""
    spacing: 9
    EText {
        width: parent.width
        text: qsTr("Bot")
        strong: true; px: 19
    }
    EText {
        width: parent.width
        visible: !!box.info?.description
        text: box.info?.description || ""
    }
    EText {
        width: parent.width
        text: box.group ? qsTr("This bot can read messages in this group. Its operator can save them.") :
                          qsTr("This bot can read your messages. Its operator can save them.")
        color: look.colors.danger; px: 15
    }
    EText {
        width: parent.width; px: 15
        strong: true
        text: box.info?.operator ? qsTr("Operator · %1").arg(box.info.operator) : qsTr("No operator specified")
    }
    EText {
        objectName: "botCheckResult"
        width: parent.width; px: 15
        visible: !!box.host && !box.paused
        muted: box.check !== "listed"
        text: box.check === "listed" ? qsTr("%1 lists this bot’s key.").arg(box.host) :
              box.check === "missing" ? qsTr("%1 does not list this bot’s key.").arg(box.host) :
              box.check === "unavailable" ? qsTr("Could not check the operator.") :
              backend.canCheckBots && backend.torOnly ? qsTr("Echo will check %1 through Tor.").arg(box.host) :
              backend.canCheckBots ? qsTr("Checking the operator reveals your IP address to %1.").arg(box.host) :
                                      qsTr("Operator checks are unavailable offline.")
    }
    EButton {
        objectName: "checkBot"
        width: parent.width
        visible: !!box.host && !box.paused && backend.canCheckBots
        glyph: box.check === "listed" ? "shield-check" : "search"
        enabled: box.check !== "checking"
        text: !enabled ? qsTr("Checking…") : qsTr("Check operator")
        onClicked: backend.checkBot(box.host,box.key)
    }
    Repeater {
        model: box.info?.commands || []
        delegate: EText {
            required property var modelData
            width: parent.width
            text: "/" + modelData.command + (modelData.description ? " · " + modelData.description : "")
            px: 15
        }
    }
}
