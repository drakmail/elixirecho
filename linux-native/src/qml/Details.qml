import QtQuick

ScreenPage {
    id: details
    objectName: "details"
    title: c.group ? qsTr("Group details") : qsTr("Chat details")
    readonly property var c: backend.chat
    readonly property var prefs: c.prefs || {}
    readonly property var colors: look.hues[c.hue || 0]
    function set(key,value) { backend.run("chatPref",{key:key,value:value}) }
    ECard {
        width: parent.width
        Avatar {
            anchors.horizontalCenter: parent.horizontalCenter
            size: 88
            name: details.c.name || ""
            emoji: details.c.avatar || ""
            photo: details.c.photo || ""
            group: !!details.c.group
            hue: details.c.hue || 0
        }
        EText {
            width: parent.width; horizontalAlignment: Text.AlignHCenter
            text: details.c.name || qsTr("Invitation")
            strong: true; px: 23
        }
        EText {
            width: parent.width; visible: !!details.c.peerName && details.c.name !== details.c.peerName
            horizontalAlignment: Text.AlignHCenter
            text: details.c.peerName || ""
            px: 15; muted: true
        }
        EText {
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            text: details.c.net === "tor" ? qsTr("Tor chat") : qsTr("Regular chat")
            px: 15; muted: true
        }
        EOption {
            visible: !details.c.group || (!!details.c.admin && !!details.c.writable)
            glyph: "pencil"; text: qsTr("Rename"); compact: true
            onClicked: details.app.show("rename")
        }
        EOption {
            visible: !!details.c.group && !!details.c.admin && !!details.c.writable
            glyph: "camera"; text: qsTr("Group picture"); compact: true
            onClicked: details.app.show("groupPicture")
        }
        EOption { glyph: "search"; text: qsTr("Search"); compact: true; onClicked: details.app.show("search") }
        Flow {
            width: parent.width
            spacing: 8
            visible: (backend.profile.preferences?.theme || "prairie") === "prairie" && (backend.profile.preferences?.accent || "auto") === "auto"
            Repeater {
                model: look.hues
                delegate: EIconButton {
                    required property int index
                    required property var modelData
                    fill: modelData.primarySoft
                    tint: modelData.onPrimarySoft
                    label: qsTr("Chat colour %1").arg(index+1)
                    glyph: index === details.c.hue ? "check" : ""
                    onClicked: details.set("hue",index)
                }
            }
        }
    }
    ECard {
        visible: !!details.c.bot
        width: parent.width
        BotInfo { width: parent.width; info: details.c.botInfo || {}; paused: !!details.c.paused }
    }
    ECard {
        width: parent.width
        visible: !!details.c.active && !details.c.bot
        EText { width: parent.width; text: qsTr("Safety code"); px: 20; strong: true }
        EText {
            width: parent.width
            text: qsTr("Compare these emoji or numbers with your contact in person or on a call.")
            muted: true; px: 15
        }
        Grid {
            columns: 5
            anchors.horizontalCenter: parent.horizontalCenter
            spacing: 8
            Repeater {
                model: details.c.emoji || []
                delegate: EText {
                    required property string modelData
                    width: Math.min(58,(details.width-120)/5)
                    horizontalAlignment: Text.AlignHCenter
                    font.family: "Noto Color Emoji"
                    text: modelData; px: 29
                }
            }
        }
        EText {
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            text: details.c.code || ""
            font.family: "monospace"
            px: Math.min(21,parent.width/16)
            strong: true
            color: details.colors.primary
        }
        EButton {
            width: parent.width
            glyph: details.prefs.verified ? "shield-check" : "check"
            text: details.prefs.verified ? qsTr("Safety code verified") : qsTr("The codes match")
            enabled: !details.prefs.verified
            colors: details.colors
            onClicked: details.set("verified",true)
        }
        EText {
            width: parent.width
            text: details.c.pq ? "MLS · X-Wing · ML-DSA-65" : "MLS · X-Wing · Ed25519"
            muted: true; px: 14
            horizontalAlignment: Text.AlignHCenter
        }
    }
    ECard {
        visible: !!details.c.group && !!details.c.active
        width: parent.width
        spacing: 2
        EText { text: qsTr("Members"); px: 20; strong: true }
        Repeater {
            model: details.c.people || []
            delegate: EOption {
                required property var modelData
                iconText: modelData.avatar || modelData.name.slice(0,1).toUpperCase()
                photo: modelData.photo || ""
                text: modelData.name + (modelData.mine ? " · "+qsTr("You") : "")
                hint: modelData.admin ? qsTr("Administrator") : modelData.bot ? qsTr("Bot") : (modelData.devices || []).join(", ")
                compact: true
                more: !!details.c.writable && !modelData.mine
                onClicked: if (more) details.app.show("member",modelData)
            }
        }
        EOption {
            visible: !!details.c.admin && !!details.c.writable
            text: qsTr("Invite contacts")
            glyph: "user-plus"
            onClicked: details.app.show("inviteGroup")
        }
        EOption {
            visible: !!details.c.admin && !!details.c.writable
            text: details.c.invite ? qsTr("Invitation link") : qsTr("Create an invitation link")
            glyph: "link"
            onClicked: details.c.invite ? details.app.show("share") : backend.run("groupLink",{approve:true})
        }
        EOption {
            visible: !!details.c.invite
            text: qsTr("Approve each newcomer")
            toggle: true; on: !!details.c.approve
            onClicked: backend.run("groupLink",{approve:!on})
        }
        EOption {
            visible: !!details.c.invite
            text: qsTr("Reset the link")
            glyph: "rotate-ccw"
            onClicked: details.app.show("reset")
        }
        Repeater {
            model: details.c.requests || []
            delegate: Column {
                required property var modelData
                width: parent.width
                spacing: 8
                EText { text: qsTr("%1 wants to join").arg(modelData.n); width: parent.width; strong: true }
                Flow {
                    width: parent.width; spacing: 8
                    EButton { text: qsTr("Accept"); kind: "primary"; onClicked: backend.run("approval",{hash:modelData.hash,value:true}) }
                    EButton { text: qsTr("Decline"); onClicked: backend.run("approval",{hash:modelData.hash,value:false}) }
                }
            }
        }
    }
    ECard {
        width: parent.width
        spacing: 0
        EOption {
            visible: !!details.c.invite && !details.c.group
            text: qsTr("Share the invitation link"); glyph: "link"; onClicked: details.app.show("share")
        }
        EOption {
            visible: !!details.c.writable && !details.c.group && !details.c.bot
            text: qsTr("Disappearing messages"); glyph: "timer"
            onClicked: details.app.show("strict")
        }
        EOption {
            visible: !!details.c.callable
            text: qsTr("Audio call"); glyph: "phone"
            onClicked: details.app.show("call",{video:false})
        }
        EOption {
            visible: !!details.c.callable
            text: qsTr("Video call"); glyph: "video"
            onClicked: details.app.show("call",{video:true})
        }
        EOption {
            glyph: "bell-off"; text: qsTr("Mute"); toggle: true
            on: !!details.prefs.muted; onClicked: details.set("muted",on ? 0 : -1)
        }
        EOption {
            glyph: "archive"; text: qsTr("Archive"); toggle: true
            on: !!details.prefs.archived; onClicked: details.set("archived",!on)
        }
        EOption {
            visible: !details.c.group
            glyph: "ban"; text: qsTr("Block"); toggle: true
            on: !!details.prefs.blocked; onClicked: details.set("blocked",!on)
        }
        EOption {
            visible: !!details.c.group && !!details.c.writable && !details.c.admin
            glyph: "arrow-left"; text: qsTr("Leave group"); danger: true
            onClicked: details.app.show("leaveGroup")
        }
        EOption {
            glyph: "trash-2"; text: qsTr("Delete chat"); danger: true
            onClicked: details.app.show("forget",details.c)
        }
    }
}
