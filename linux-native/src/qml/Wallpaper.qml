import QtQuick

Image {
    id: bg
    property string wall: look.wall
    property int tile: 420
    readonly property real ratio: Screen.devicePixelRatio
    sourceSize.width: Math.max(2,Math.round(width*ratio))
    sourceSize.height: Math.max(2,Math.round(height*ratio))
    source: wall && wall !== "none" ? "image://echo/wall/" + (look.dark ? "dark/" : "light/") + wall + "/" + Math.round(tile*ratio) : ""
    asynchronous: true
    retainWhileLoading: true
    cache: false
}
