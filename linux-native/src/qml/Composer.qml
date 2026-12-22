import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Basic as Basic

BottomBar {
    id: composer
    objectName: "composer"
    property var app: Basic.ApplicationWindow.window
    required property var colors
    required property var chat
    required property real inner
    property bool frozen: false
    property string banner
    property var reference: ({})
    property bool editing: false
    property bool initialized: false
    property bool restoring: false
    property string beforeEdit: ""
    property string previousChat: ""
    property string inFlight: ""
    property bool hasText: input.text.trim().length > 0
    property bool dismissed: false
    readonly property var mention: chat.group && chat.writable && !editing && !dismissed && !frozen &&
                                   input.selectionStart === input.selectionEnd &&
                                   input.activeFocus && !input.inputMethodComposing ?
        input.text.slice(0,input.cursorPosition).match(/(?:^|\s)@([^\s@]{0,30})$/) : null
    readonly property var matches: mention ? backend.mentions(mention[1]) : []
    function complete(index) {
        if (!mention || !matches[index]) return
        const start = input.cursorPosition - mention[1].length - 1
        const replacement = "@" + matches[index].name + " "
        input.remove(start,input.cursorPosition)
        input.insert(start,replacement)
        input.cursorPosition = start + replacement.length
        input.forceActiveFocus()
    }
    signal sent()
    color: look.colors.bar
    minimumHeight: stack.height + (chat.paused ? 0 : 14)
    function submit() {
        if (frozen || !hasText || backend.busy || !chat.id) return
        inFlight = input.text
        if (editing)
            backend.run("control",{kind:"edit",uid:reference.uid,value:input.text.trim()})
        else
            backend.run("send",{text:input.text.trim(),uid:reference.uid || ""})
    }
    function restoreText(text) {
        input.text = text
        input.cursorPosition = input.text.length
        // Existing colons in a draft or an edited message are not new triggers.
        emoji.dismissed = input.text.includes(":")
    }
    function reset() {
        const restore = editing ? beforeEdit : ""
        reference = {}
        editing = false
        beforeEdit = ""
        restoreText(restore)
    }
    function loadDraft() {
        if (!app || !chat.id || previousChat === chat.id) return
        restoring = true
        inFlight = ""
        reset()
        previousChat = chat.id
        restoreText(app.drafts[chat.id] ?? chat.prefs?.draft ?? "")
        restoring = false
        if (!frozen) input.forceActiveFocus()
    }
    onChatChanged: if (initialized) loadDraft()
    Component.onCompleted: {
        initialized = true
        loadDraft()
    }
    Connections {
        target: composer.app
        function onRespond(m,edit) {
            if (edit && !composer.editing) composer.beforeEdit = input.text
            if (!edit && composer.editing) composer.reset()
            composer.reference = m
            composer.editing = edit
            if (edit) composer.restoreText(m.text)
            input.forceActiveFocus()
            input.cursorPosition = input.text.length
        }
        function onInsertEmoji(symbol) {
            input.insert(input.cursorPosition,symbol)
            input.forceActiveFocus()
        }
        function onScheduleRequested() {
            if (composer.hasText) composer.app.show("schedule",{text: input.text})
            else composer.app.toast(qsTr("Write a message first."))
        }
    }
    Connections {
        target: backend
        function onChanged() {
            if (!composer.reference.uid || composer.previousChat !== composer.chat.id) return
            const message = backend.messages.item(composer.reference.uid)
            if (message.uid && !message.deleted) composer.reference = message
            else if (composer.editing) composer.reset()
            else composer.reference = {}
        }
        function onDone(action,result) {
            if (action === "upload" && result === composer.chat.id && composer.app.dialog !== "voice") composer.reset()
            if (action === "schedule" || (composer.inFlight && (action === "send" || action === "control"))) {
                if (action === "schedule" || input.text === composer.inFlight) composer.reset()
                composer.inFlight = ""
                composer.sent()
                input.forceActiveFocus()
            }
        }
        function onError(operation,text) {
            if (operation === "send" || operation === "schedule") backend.stageDraft(composer.chat.id || "",input.text)
            if (operation === "send" || operation === "control") composer.inFlight = ""
        }
    }
    Column {
        id: stack
        anchors.centerIn: parent
        width: composer.inner
        spacing: 8
        ListView {
            width: parent.width
            visible: count > 0 && !composer.frozen && !composer.editing
            height: visible ? Math.max(36,36*look.scale) : 0
            orientation: ListView.Horizontal
            clip: true
            spacing: 6
            model: composer.chat.commands || []
            delegate: EButton {
                objectName: "botCommand"
                required property var modelData
                text: "/" + modelData.command
                buttonHeight: 36; px: 15
                colors: composer.colors
                ToolTip.visible: hovered
                ToolTip.text: modelData.description || modelData.name
                onClicked: {
                    const prefix = text + " "
                    if (input.text.startsWith("/"))
                        input.text = input.text.replace(/^\/\S*\s?/,prefix)
                    else
                        input.text = prefix + input.text
                    input.cursorPosition = input.text.length
                    input.forceActiveFocus()
                }
            }
        }
        ListView {
            id: suggestions
            objectName: "mentions"
            visible: count > 0
            model: composer.matches
            width: parent.width
            height: visible ? Math.min(3,count)*46 : 0
            clip: true
            boundsBehavior: Flickable.StopAtBounds
            onModelChanged: currentIndex = 0
            delegate: AbstractButton {
                id: suggestion
                required property int index
                required property var modelData
                width: suggestions.width
                height: 46
                focusPolicy: Qt.NoFocus
                hoverEnabled: true
                text: modelData.name
                onClicked: composer.complete(index)
                background: Rectangle {
                    radius: 16
                    color: suggestion.hovered || suggestion.index === suggestions.currentIndex ?
                           composer.colors.primarySoft : "transparent"
                }
                contentItem: Row {
                    leftPadding: 6; spacing: 10
                    Avatar { anchors.verticalCenter: parent.verticalCenter; size: 34; emoji: suggestion.modelData.avatar; name: suggestion.text; photo: suggestion.modelData.photo || "" }
                    EText { anchors.verticalCenter: parent.verticalCenter; width: parent.width - 60; text: suggestion.text; single: true }
                }
            }
        }
        EText {
            width: parent.width
            visible: composer.frozen && !composer.chat.paused
            text: composer.banner
            muted: true
            horizontalAlignment: Text.AlignHCenter
        }
        EOption {
            objectName: "pausedChat"
            visible: !!composer.chat.paused
            compact: true
            glyph: "clock"
            text: qsTr("Chat paused")
            hint: backend.profile.torForced ? qsTr("Restart Echo without --tor-only and connect directly to resume this chat.") :
                  composer.chat.net === "tor" ? qsTr("Turn on Tor in Settings to resume this chat.") :
                                               qsTr("Turn off Tor in Settings to resume this chat.")
            more: !backend.profile.torForced
            enabled: more
            opacity: 1
            onClicked: composer.app.go("settings")
        }
        Row {
            visible: !composer.frozen && !!composer.reference.uid
            width: parent.width
            Column {
                width: parent.width - 44
                EText { text: composer.editing ? qsTr("Edit message") : qsTr("Reply to %1").arg(composer.reference.sender || ""); strong: true; px: 15 }
                EText { width: parent.width; single: true; text: composer.reference.text || ""; px: 15; muted: true }
            }
            EIconButton {
                glyph: "x"; label: qsTr("Cancel")
                onClicked: {
                    if (composer.editing) composer.reset()
                    composer.reference = {}
                    composer.editing = false
                    input.forceActiveFocus()
                }
            }
        }
        EmojiSuggestions {
            id: emoji
            editor: input
            colors: composer.colors
        }
        Row {
            visible: !composer.frozen
            width: parent.width
            spacing: 8
            Rectangle {
                id: pill
                width: parent.width-60
                height: Math.max(52, Math.min(input.contentHeight + 22, 162))
                radius: 26
                color: look.colors.surface3
                EIconButton {
                    id: smiles
                    anchors.left: parent.left
                    anchors.bottom: parent.bottom
                    size: 52
                    glyph: "smile"; tint: look.colors.textMuted
                    label: qsTr("Emoji")
                    onClicked: composer.app.show("emoji")
                }
                Flickable {
                    id: textScroll
                    anchors.left: smiles.right
                    anchors.right: attach.visible ? attach.left : parent.right
                    anchors.rightMargin: attach.visible ? 0 : 16
                    height: parent.height
                    contentWidth: width
                    contentHeight: input.height
                    boundsBehavior: Flickable.StopAtBounds
                    clip: true
                    Basic.TextArea {
                        id: input
                        objectName: "messageInput"
                        width: textScroll.width
                        height: Math.max(textScroll.height,contentHeight + 22)
                        padding: 0
                        verticalAlignment: TextEdit.AlignVCenter
                        textFormat: TextEdit.PlainText
                        wrapMode: TextEdit.Wrap
                        selectByMouse: true
                        font.family: "Figtree Light"
                        font.pixelSize: Math.round(17*look.scale)
                        placeholderText: qsTr("Message")
                        placeholderTextColor: look.colors.textMuted
                        color: look.colors.text
                        selectionColor: composer.colors.primary
                        selectedTextColor: composer.colors.onPrimary
                        background: null
                        onTextChanged: {
                            composer.dismissed = false
                            if (composer.restoring || composer.editing || !composer.app || backend.locked ||
                                !composer.chat.id || composer.chat.id !== composer.previousChat) return
                            composer.app.drafts[composer.chat.id] = text
                            backend.stageDraft(composer.chat.id,text)
                        }
                        onCursorPositionChanged: composer.dismissed = false
                        Keys.forwardTo: [emoji]
                        Keys.onShortcutOverride: event => {
                            if (event.key === Qt.Key_Escape && (suggestions.visible || emoji.visible)) event.accepted = true
                        }
                        onCursorRectangleChanged: {
                            const top = cursorRectangle.y
                            const bottom = top+cursorRectangle.height
                            if (top < textScroll.contentY) textScroll.contentY = top
                            else if (bottom > textScroll.contentY + textScroll.height)
                                textScroll.contentY = bottom - textScroll.height
                        }
                        Keys.onPressed: event => {
                            if (suggestions.visible && !inputMethodComposing) {
                                if (event.key === Qt.Key_Escape) {
                                    composer.dismissed = true
                                    event.accepted = true
                                    return
                                }
                                if (event.key === Qt.Key_Up || event.key === Qt.Key_Down) {
                                    suggestions.currentIndex = (suggestions.currentIndex + suggestions.count +
                                                                 (event.key === Qt.Key_Up ? -1 : 1)) % suggestions.count
                                    event.accepted = true
                                    return
                                }
                                if ([Qt.Key_Return,Qt.Key_Enter,Qt.Key_Tab].includes(event.key) && !(event.modifiers & Qt.ShiftModifier)) {
                                    composer.complete(suggestions.currentIndex)
                                    event.accepted = true
                                    return
                                }
                            }
                            if ((event.key === Qt.Key_Return || event.key === Qt.Key_Enter) && !(event.modifiers & Qt.ShiftModifier) && !inputMethodComposing) {
                                event.accepted = true
                                composer.submit()
                            }
                        }
                    }
                }
                EIconButton {
                    id: attach
                    objectName: "attach"
                    visible: !!composer.chat.writable && !composer.editing
                    anchors.right: parent.right
                    anchors.bottom: parent.bottom
                    size: 52
                    glyph: "plus"; tint: look.colors.textMuted
                    label: qsTr("Attach")
                    onClicked: composer.app.show("attach",{caption:input.text})
                }
            }
            EIconButton {
                id: sendButton
                objectName: "sendMessage"
                size: 52
                anchors.bottom: parent.bottom
                property bool audio: !composer.hasText && !composer.editing && !!composer.chat.writable
                glyph: composer.editing ? "check" : audio ? "mic" : "send-horizontal"
                fill: composer.hasText ? composer.colors.primary : composer.colors.primarySoft
                tint: composer.hasText ? composer.colors.onPrimary : composer.colors.onPrimarySoft
                label: audio ? qsTr("Voice message") : qsTr("Send")
                onClicked: audio ? composer.app.show("voice") : composer.submit()
                onPressAndHold: if (composer.hasText && composer.chat.writable) composer.app.scheduleRequested()
            }
        }
    }
}
