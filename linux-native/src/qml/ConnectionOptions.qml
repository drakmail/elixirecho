import QtQuick

Column {
    id: options
    width: parent.width
    property bool confirmFirst: false
    property bool showStartupOption: true
    property bool torOnly: backend.torOnly
    property bool askAtStartup: backend.profile.preferences?.askAtStartup !== false
    EOption {
        objectName: "torOnly"
        text: qsTr("Tor only")
        hint: (options.torOnly ? qsTr("Regular chats are paused. If Tor is unavailable, Echo stays offline.") :
                                qsTr("Use Tor for relays and attachments. Regular chats will pause."))
                + (backend.profile.torForced ? " " + qsTr("Enabled for this session on the command line.") : "")
        toggle: true
        on: options.torOnly
        enabled: !backend.profile.torForced
        Accessible.role: Accessible.CheckBox
        Accessible.checked: on
        onClicked: {
            if (options.confirmFirst) options.torOnly = !on
            else backend.run("pref", {key:"torOnly", value:!on})
        }
    }
    EOption {
        objectName: "askAtStartup"
        visible: options.showStartupOption
        text: qsTr("Ask at startup")
        toggle: true
        on: options.askAtStartup
        compact: true
        Accessible.role: Accessible.CheckBox
        Accessible.checked: on
        onClicked: {
            if (options.confirmFirst) options.askAtStartup = !on
            else backend.run("pref", {key:"askAtStartup", value:!on})
        }
    }
}
