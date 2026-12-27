import QtQuick
import QtQuick.Controls

Flow {
    id: picker
    property string current
    property string photo
    property bool allowPhoto: false
    property bool allowInitial: false
    spacing: 8
    width: Math.min(parent.width, 328)
    Connections {
        target: backend
        function onPhotoSelected(data) {
            if (!picker.visible || !picker.allowPhoto) return
            picker.photo = data
            picker.current = ""
        }
    }
    AbstractButton {
        id: choosePhoto
        visible: picker.allowPhoto
        width: 48; height: 48
        Accessible.name: qsTr("Choose a photo")
        contentItem: Item {
            EIcon { visible: !picker.photo; anchors.centerIn: parent; glyph: "camera"; tint: look.colors.primary }
            Avatar { visible: !!picker.photo; anchors.centerIn: parent; size: 42; photo: picker.photo }
        }
        background: Rectangle {
            radius: 24; color: look.colors.surface2
            border.width: picker.photo || choosePhoto.visualFocus ? 2 : 0
            border.color: look.colors.primary
        }
        onClicked: backend.choosePhoto()
    }
    Repeater {
        model: picker.allowInitial ? [""].concat(backend.avatars) : backend.avatars
        delegate: AbstractButton {
            id: button
            required property string modelData
            width: 48
            height: 48
            hoverEnabled: true
            Accessible.name: modelData || qsTr("Initial")
            Accessible.role: Accessible.RadioButton
            Accessible.checked: !picker.photo && picker.current === modelData
            background: Rectangle {
                radius: 24
                color: (!picker.photo && picker.current === button.modelData) || button.hovered ? look.colors.primarySoft : look.colors.surface2
                border.width: (!picker.photo && picker.current === button.modelData) || button.visualFocus ? 2 : 0
                border.color: look.colors.primary
            }
            contentItem: EText {
                horizontalAlignment: Text.AlignHCenter
                text: button.modelData || "Aa"
                px: button.modelData ? 24 : 16
                font.family: button.modelData ? "Noto Color Emoji" : "Figtree Light"
            }
            onClicked: { picker.photo = ""; picker.current = modelData }
        }
    }
}
