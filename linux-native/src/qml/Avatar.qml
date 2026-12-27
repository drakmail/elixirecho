import QtQuick

Item {
    id: av
    property string name: "?"
    property string emoji: ""
    property string photo: ""
    property bool group: false
    property bool pending: false
    property int hue: -1
    property int size: 52
    readonly property var colors: hue < 0 ? look.colors : look.hues[hue]
    readonly property color fill: pending ? look.colors.surface3 : hue >= 0 && backend.profile.preferences?.theme !== "pop" && backend.profile.preferences?.theme !== "jardin" && backend.profile.preferences?.theme !== "terrasse" ? colors.primarySoft : look.colors["avatar"+look.avatarIndex(name)]
    width: size
    height: size
    Rectangle {
        visible: !av.group
        anchors.fill: parent
        color: av.fill
        radius: width/2
    }
    EIcon { visible: av.group; size: av.size; glyph: "seal-shape"; tint: av.fill }
    EText {
        visible: portrait.status !== Image.Ready
        anchors.centerIn: parent
        color: av.hue < 0 ? look.colors.onAvatar : av.colors.onPrimarySoft
        strong: true
        px: av.size * (av.emoji.length > 0 ? 0.47 : 0.39)
        text: av.emoji || Array.from(av.name.trim() || "?")[0].toUpperCase()
        font.family: av.emoji.length > 0 ? "Noto Color Emoji" : "Figtree Light"
    }
    Image {
        id: portrait
        anchors.fill: parent
        cache: false
        sourceSize: Qt.size(av.size*2,av.size*2)
        source: av.photo ? "image://echo/portrait/" + (av.group ? "group/" : "person/") +
                          av.photo.replace(/\//g,"_").replace(/\+/g,"-") : ""
    }
}
