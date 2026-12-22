import QtQuick
import QtQuick.Controls

Item {
    id: feed
    objectName: "posts"
    property var app: ApplicationWindow.window
    readonly property var groups: backend.chats.filter(c => c.group && c.writable)
    readonly property var hidden: backend.profile.preferences?.postsHiddenTypes || []
    readonly property var posts: backend.posts.filter(p => !hidden.includes(p.category))
    function compose() { if (groups.length) app.show("post"); else app.go("group") }
    function read() { if (visible && app?.active && backend.newPosts) backend.run("postsSeen",{}) }
    onVisibleChanged: read()
    Component.onCompleted: read()
    Connections {
        target: backend
        function onPostsChanged() { feed.read() }
    }
    Connections {
        target: feed.app
        function onActiveChanged() { feed.read() }
    }
    PostLabels { id: labels }
    Item {
        anchors.horizontalCenter: parent.horizontalCenter
        width: Math.min(670,parent.width)
        height: parent.height
        TopBar {
            id: bar
            width: parent.width-32
            anchors.horizontalCenter: parent.horizontalCenter
            title: qsTr("Posts"); back: false
            EIconButton { glyph: "settings"; label: qsTr("Feed settings"); onClicked: feed.app.show("postSettings") }
            EIconButton { glyph: "square-pen"; label: qsTr("New post"); onClicked: feed.compose() }
        }
        ListView {
            id: list
            anchors.top: bar.bottom
            anchors.bottom: tabs.top
            anchors.horizontalCenter: parent.horizontalCenter
            width: parent.width-32
            clip: true
            spacing: 12
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}
            model: feed.posts
            header: Column {
                width: list.width
                spacing: 14
                bottomPadding: 16
                EText { width: parent.width; muted: true; px: 15; text: qsTr("News from your groups. Only members can read it.") }
                Flow {
                    width: parent.width
                    spacing: 6
                    Repeater {
                        model: labels.categories
                        delegate: PostTag {
                            required property var modelData
                            category: modelData
                            chosen: !feed.hidden.includes(category[0])
                            onClicked: backend.run("postFilter",{key:"postsHiddenTypes",uid:category[0],value:chosen})
                        }
                    }
                }
                EOption {
                    objectName: "composePost"
                    visible: feed.groups.length > 0
                    text: qsTr("What's new, %1?").arg(backend.profile.name?.split(" ")[0] || "")
                    iconText: backend.profile.avatar || "👤"
                    photo: backend.profile.photo || ""
                    more: true
                    background: Rectangle { color: look.colors.surface; radius: 24 }
                    onClicked: feed.compose()
                }
                Column {
                    visible: !feed.posts.length
                    width: parent.width
                    spacing: 12
                    topPadding: 32
                    Image { anchors.horizontalCenter: parent.horizontalCenter; width: 56; height: 56; source: "qrc:/echolinux.svg"; sourceSize: Qt.size(112,112) }
                    EText { width: parent.width; text: backend.posts.length ? qsTr("No posts match these categories") : qsTr("No posts yet"); strong: true; px: 20; horizontalAlignment: Text.AlignHCenter }
                    EText {
                        width: Math.min(420,parent.width); anchors.horizontalCenter: parent.horizontalCenter
                        text: backend.posts.length ? qsTr("Select more categories above.") : qsTr("Share some news with one of your groups. Only its members can read it.")
                        muted: true; px: 15; horizontalAlignment: Text.AlignHCenter
                    }
                    EButton {
                        visible: !feed.groups.length
                        anchors.horizontalCenter: parent.horizontalCenter
                        text: qsTr("New group"); kind: "primary"
                        onClicked: feed.compose()
                    }
                }
            }
            delegate: PostCard {
                required property var modelData
                width: list.width
                post: modelData
                group: backend.chats.find(c => c.id === modelData.chat) || ({})
                catalog: labels
            }
            footer: Item { height: 20 }
        }
        TabBarEcho { id: tabs; anchors.bottom: parent.bottom; width: parent.width; current: "posts" }
    }
}
