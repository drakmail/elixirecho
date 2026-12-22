import QtQuick

Image {
    property string glyph
    property color tint: look.colors.text
    property int size: 24
    width: size
    height: size
    sourceSize: Qt.size(size*2,size*2)
    source: glyph.length ? "image://echo/" + glyph + "/" + tint.toString().slice(-6) : ""
    fillMode: Image.PreserveAspectFit
    mirror: translator.rtl && ["arrow-left", "send-horizontal", "chevron-right", "reply", "forward"].indexOf(glyph) >= 0
}
