import QtQuick

ScreenPage {
    id: screen
    title: qsTr("New group")
    full: true
    property var chosen: []
    function choose(id) {
        if (chosen.includes(id)) chosen = chosen.filter(t => t !== id)
        else chosen = chosen.concat([id])
    }
    function submit(link) {
        if (backend.busy) return
        if (!name.text.trim()) { name.forceActiveFocus(); return }
        screen.app.pendingShare = link ? "groupLink" : ""
        backend.run("group", {name: name.text,avatar: picker.current,photo: picker.photo,people: chosen})
    }
    ECard {
        width: parent.width
        EText { width: parent.width; strong: true; text: qsTr("Group name") }
        EField {
            id: name
            objectName: "groupName"
            width: parent.width
            placeholderText: qsTr("Name your group")
            maximumLength: 60
            onAccepted: screen.submit(false)
        }
        EText { width: parent.width; strong: true; text: qsTr("Add a picture") }
        AvatarPicker { id: picker; allowPhoto: true }
        Column {
            width: parent.width
            Repeater {
                model: backend.chats.filter(c => c.writable && !c.group)
                delegate: EOption {
                    required property var modelData
                    iconText: modelData.avatar || modelData.name.slice(0,1).toUpperCase()
                    photo: modelData.photo || ""
                    text: modelData.name
                    toggle: true
                    on: screen.chosen.includes(modelData.id)
                    onClicked: screen.choose(modelData.id)
                }
            }
        }
        EButton {
            objectName: "createGroup"
            width: parent.width
            text: qsTr("Create group")
            kind: "primary"
            enabled: !backend.busy
            onClicked: screen.submit(false)
        }
        EButton {
            width: parent.width
            text: qsTr("Create and invite by text or email")
            enabled: !backend.busy
            onClicked: screen.submit(true)
        }
        EText {
            width: parent.width
            text: qsTr("Selected contacts get the invitation in their chat with you. You can share an invitation link with others.")
            muted: true
            px: 15
        }
    }
}
