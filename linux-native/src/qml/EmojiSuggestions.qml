import QtQuick
import QtQuick.Controls

Rectangle {
    id: bar
    objectName: "emojiSuggestions"
    required property TextEdit editor
    property var colors: look.colors
    property bool dismissed: false
    readonly property var match: enabled && !dismissed && editor.visible && editor.activeFocus &&
                                 !editor.inputMethodComposing && editor.selectionStart === editor.selectionEnd ?
                                 backend.emojiSuggestions(editor.text, editor.cursorPosition) : ({})
    readonly property var choices: match.items || []
    readonly property int cell: Math.round(44 * look.scale)
    readonly property int slots: Math.max(1, Math.round((width - 8 - Math.min(width * 0.34, 144 * look.scale)) / cell))
    visible: choices.length > 0
    implicitHeight: visible ? cell + 8 : 0
    implicitWidth: Math.min(parent.width, choices.length * cell + Math.round(156 * look.scale) + 8)
    radius: height / 2
    color: look.colors.surface
    border.color: look.colors.line

    Connections {
        // Only a newly inserted colon ends Esc dismissal. Moving the caret or
        // erasing text back to the old colon must not reopen the list.
        target: bar.dismissed ? backend.textDocument(bar.editor.textDocument) : null
        function onContentsChange(position, removed, added) {
            if (added > 0 && bar.editor.getText(position, position + added).includes(":"))
                bar.dismissed = false
        }
    }

    function complete(index) {
        const symbol = choices[index]?.symbol
        if (!symbol) return
        const start = match.start
        // Selecting changes the model. Keep the symbol and offsets from before the edit.
        editor.select(start, match.end)
        editor.cursorSelection.text = symbol
        editor.cursorPosition = start + symbol.length
        editor.forceActiveFocus()
    }

    Keys.onPressed: event => {
        if (!visible || editor.inputMethodComposing) return
        if (event.text === ":" && match.exact) {
            complete(0)
        } else if (event.modifiers & (Qt.ShiftModifier | Qt.ControlModifier | Qt.AltModifier | Qt.MetaModifier)) {
            return
        } else if (event.key === Qt.Key_Escape) {
            dismissed = true
        } else if ([Qt.Key_Return, Qt.Key_Enter, Qt.Key_Tab].includes(event.key)) {
            complete(list.currentIndex)
        } else if ([Qt.Key_Left, Qt.Key_Right, Qt.Key_Up, Qt.Key_Down].includes(event.key)) {
            const back = list.effectiveLayoutDirection === Qt.RightToLeft ? Qt.Key_Right : Qt.Key_Left
            const previous = event.key === Qt.Key_Up || event.key === back
            list.currentIndex = (list.currentIndex + choices.length + (previous ? -1 : 1)) % choices.length
        } else {
            return
        }
        event.accepted = true
    }

    ListView {
        id: list
        objectName: "emojiChoices"
        anchors.left: parent.left
        anchors.leftMargin: 4
        y: 4
        width: Math.min(bar.slots, count) * bar.cell
        height: bar.cell
        orientation: ListView.Horizontal
        boundsBehavior: Flickable.StopAtBounds
        snapMode: ListView.SnapToItem
        clip: true
        model: bar.choices
        onModelChanged: {
            currentIndex = 0
            positionViewAtBeginning()
        }
        WheelHandler {
            target: null
            enabled: list.count > bar.slots
            onWheel: event => {
                const step = event.angleDelta.y > 0 ? -1 : 1
                list.currentIndex = Math.max(0, Math.min(list.count - 1, list.currentIndex + step))
            }
        }
        delegate: AbstractButton {
            id: choice
            required property var modelData
            required property int index
            objectName: "emojiChoice" + index
            width: bar.cell
            height: bar.cell
            hoverEnabled: true
            focusPolicy: Qt.NoFocus
            Accessible.name: ":" + modelData.name + ":"
            Accessible.selected: index === list.currentIndex
            ToolTip.text: Accessible.name
            ToolTip.visible: hovered && index !== list.currentIndex
            ToolTip.delay: 500
            onClicked: bar.complete(index)
            contentItem: EText {
                text: choice.modelData.symbol
                font.family: "Noto Color Emoji"
                px: 25
                horizontalAlignment: Text.AlignHCenter
            }
            background: Rectangle {
                radius: width / 2
                color: choice.index === list.currentIndex ? bar.colors.primarySoft :
                       choice.hovered ? look.colors.surface3 : "transparent"
            }
        }
        ScrollIndicator.horizontal: ScrollIndicator {}
    }
    Rectangle {
        anchors.left: list.right
        anchors.verticalCenter: parent.verticalCenter
        width: 1
        height: bar.cell * 0.58
        color: look.colors.line
    }
    EText {
        anchors.left: list.right
        anchors.leftMargin: 8
        anchors.right: parent.right
        anchors.rightMargin: 12
        anchors.verticalCenter: parent.verticalCenter
        horizontalAlignment: Text.AlignHCenter
        text: bar.choices[list.currentIndex] ? ":" + bar.choices[list.currentIndex].name + ":" : ""
        single: true
        strong: true
        px: 15
        color: bar.colors.primary
    }
}
