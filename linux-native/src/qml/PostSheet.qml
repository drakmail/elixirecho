import QtQuick
import QtQuick.Controls

Loader {
    id: panel
    required property var host
    readonly property var app: host.app
    readonly property var post: host.dataIn || ({})
    readonly property var group: backend.chats.find(c => c.id === post.chat) || ({})
    readonly property bool admin: !!group.me && group.me === group.creator
    readonly property var groups: backend.chats.filter(c => c.group && c.writable)
    PostLabels { id: labels }
    function act(action,value) { backend.run("control",{chat:post.chat,uid:post.uid,kind:action,value:value}) }
    sourceComponent: {
        switch (host.kind) {
        case "post": return compose
        case "postReplies": return replies
        case "postMenu": return menu
        case "reportPost": return report
        case "sharePost": return share
        case "postSettings": return settings
        }
        return null
    }
    Component {
        id: compose
        Column {
            id: form
            spacing: 12
            property bool allow: false
            property string category: "news"
            property string photo: ""
            property string destination: panel.groups[0]?.id || ""
            Component.onDestruction: backend.clearPostPhoto()
            Connections {
                target: backend
                function onPostPhotoSelected(preview) {
                    form.photo = preview
                    if (!postText.text.trim()) form.category = "photo"
                }
            }
            EArea {
                id: postText; objectName: "postText"
                width: parent.width; placeholderText: qsTr("Write a post")
                Component.onCompleted: forceActiveFocus()
            }
            EText { visible: postText.text.length > 4000; text: qsTr("Keep the post under 4,000 characters."); color: look.colors.danger; width: parent.width }
            Flow {
                width: parent.width; spacing: 6
                Repeater {
                    model: labels.categories
                    delegate: PostTag {
                        required property var modelData
                        category: modelData
                        chosen: form.category === category[0]
                        onClicked: form.category = category[0]
                    }
                }
            }
            Image {
                id: photoPreview
                source: form.photo
                cache: false
                visible: !!form.photo
                width: parent.width
                sourceSize: Qt.size(800,500)
                height: visible ? Math.min(width*0.62,230) : 0
                fillMode: Image.PreserveAspectFit
                EIconButton {
                    glyph: "x"; fill: look.colors.surface; label: qsTr("Remove photo")
                    anchors.right: parent.right
                    onClicked: { form.photo = ""; backend.clearPostPhoto() }
                }
            }
            EButton {
                width: parent.width; visible: !form.photo
                glyph: "image"; text: qsTr("Add photo")
                onClicked: backend.choosePostPhoto()
            }
            EText { text: qsTr("Group"); strong: true }
            ComboBox {
                id: selection
                width: parent.width
                model: panel.groups
                textRole: "name"; valueRole: "id"
                currentIndex: panel.groups.findIndex(c => c.id === form.destination)
                onActivated: index => form.destination = panel.groups[index].id
                Accessible.name: qsTr("Group")
            }
            EOption { text: qsTr("Allow sharing"); compact: true; toggle: true; on: form.allow; onClicked: form.allow = !form.allow }
            EButton {
                objectName: "publishPost"
                width: parent.width; kind: "primary"
                text: backend.transferring ? qsTr("Uploading…") : qsTr("Publish")
                enabled: selection.currentIndex >= 0 && (!!postText.text.trim() || !!form.photo) &&
                         postText.text.length <= 4000 && !backend.busy && !backend.transferring
                onClicked: {
                    if (form.photo) backend.publishPhoto(form.destination,postText.text.trim(),form.category,form.allow)
                    else backend.run("post",{chat:form.destination,text:postText.text.trim(),category:form.category,shareable:form.allow})
                }
            }
        }
    }
    Component {
        id: replies
        Column {
            spacing: 10
            EText { width: parent.width; text: panel.post.text || ""; maximumLineCount: 3; elide: Text.ElideRight; muted: true; px: 15 }
            Repeater {
                model: panel.post.replies || []
                delegate: ECard {
                    id: replyCard
                    required property var modelData
                    color: look.colors.surface2
                    width: parent.width; inset: 12; radius: 18; spacing: 4
                    Row {
                        width: parent.width
                        EText { width: parent.width-deleteButton.width; text: replyCard.modelData.sender || "?"; strong: true; px: 15; anchors.verticalCenter: parent.verticalCenter }
                        EIconButton {
                            id: deleteButton
                            visible: panel.admin || !!replyCard.modelData.mine
                            glyph: "trash-2"; size: 34; iconSize: 18; label: qsTr("Delete reply")
                            onClicked: panel.app.show("removePost",Object.assign({},panel.post,{replyId:replyCard.modelData.ref.k+":"+replyCard.modelData.ref.i}))
                        }
                    }
                    LinkedText { width: parent.width; content: replyCard.modelData.text }
                }
            }
            EArea { id: reply; objectName: "postReply"; width: parent.width; placeholderText: qsTr("Reply") }
            EButton {
                objectName: "submitPostReply"
                width: parent.width; kind: "primary"; text: qsTr("Send")
                enabled: !backend.busy && !!reply.text.trim() && reply.text.length <= 2000
                onClicked: panel.act("post-reply",reply.text.trim())
            }
        }
    }
    Component {
        id: menu
        Column {
            EOption {
                glyph: "reply"; text: qsTr("Reply")
                onClicked: panel.app.show("postReplies",panel.post)
            }
            EOption {
                visible: !!panel.post.canShare
                glyph: "forward"; text: qsTr("Share")
                onClicked: panel.app.show("sharePost",panel.post)
            }
            EOption {
                glyph: "eye-off"; text: qsTr("Hide this post")
                onClicked: panel.act("hide",null)
            }
            EOption {
                visible: !panel.post.mine
                glyph: "bell-off"; text: qsTr("Hide posts by %1").arg(panel.post.sender || "")
                onClicked: {
                    backend.run("postFilter",{key:"postsMuted",chat:panel.post.chat,uid:panel.post.author,value:true})
                    panel.host.close()
                }
            }
            EOption {
                visible: !panel.post.mine && !panel.admin
                glyph: "circle-alert"; text: qsTr("Report to administrator")
                onClicked: panel.app.show("reportPost",panel.post)
            }
            EOption {
                visible: panel.admin || !!panel.post.mine
                glyph: "trash-2"; danger: true; text: qsTr("Delete")
                onClicked: panel.app.show("removePost",panel.post)
            }
        }
    }
    Component {
        id: report
        Column {
            id: reportForm
            spacing: 8
            property string reason: ""
            EText { width: parent.width; text: qsTr("The reason goes to the group administrator. This post will be hidden for you."); muted: true; px: 15 }
            Repeater {
                model: labels.reasons
                delegate: EOption {
                    required property var modelData
                    compact: true; text: modelData[1]
                    glyph: reportForm.reason === modelData[0] ? "check" : ""
                    onClicked: reportForm.reason = modelData[0]
                }
            }
            EButton { width: parent.width; enabled: !!reportForm.reason && !backend.busy; kind: "primary"; text: qsTr("Report"); onClicked: panel.act("post-report",reportForm.reason) }
        }
    }
    Component {
        id: share
        Column {
            spacing: 8
            readonly property var choices: panel.groups.filter(c => c.id !== panel.post.chat)
            EText { width: parent.width; muted: true; px: 15; text: qsTr("The original author's name will be visible to the other group.") }
            EText { visible: !parent.choices.length; width: parent.width; text: qsTr("There are no other groups to share with.") }
            Repeater {
                model: parent.choices
                delegate: EOption {
                    required property var modelData
                    text: modelData.name; iconText: modelData.avatar || "👥"; photo: modelData.photo || ""
                    onClicked: backend.run("sharePost",{chat:panel.post.chat,uid:panel.post.uid,target:modelData.id})
                }
            }
        }
    }
    Component {
        id: settings
        Column {
            spacing: 8
            property var muted: backend.profile.preferences?.postsMuted || []
            EText { width: parent.width; text: qsTr("Posts stay in the feed for 30 days. Choose categories at the top of the feed."); px: 15; muted: true }
            EText { width: parent.width; text: qsTr("Hidden authors"); strong: true }
            EText { width: parent.width; visible: !parent.muted.length; text: qsTr("No hidden authors"); px: 15; muted: true }
            Repeater {
                model: parent.muted
                delegate: EOption {
                    required property string modelData
                    property string chatId: modelData.split(":")[0]
                    property string person: modelData.split(":")[1]
                    property var group: backend.chats.find(c => c.id === chatId)
                    visible: !!group
                    text: (group?.people || []).find(p => p.person === person)?.name || "?"
                    hint: group?.name || ""
                    glyph: "eye"; more: true
                    Accessible.name: qsTr("Show posts by %1").arg(text)
                    onClicked: backend.run("postFilter",{key:"postsMuted",chat:chatId,uid:person,value:false})
                }
            }
        }
    }
}
