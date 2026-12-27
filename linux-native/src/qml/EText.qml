import QtQuick

Text {
    property real px: 17
    property bool muted: false
    property bool strong: false
    property bool single: false
    font.pixelSize: Math.round(px * look.scale)
    font.weight: strong ? Font.DemiBold : Font.Normal
    font.family: "Figtree Light"
    color: muted ? look.colors.textMuted : look.colors.text
    textFormat: Text.PlainText
    wrapMode: single ? Text.NoWrap : Text.Wrap
    elide: single ? Text.ElideRight : Text.ElideNone
    lineHeightMode: Text.FixedHeight
    lineHeight: Math.ceil(font.pixelSize * 1.44)
    horizontalAlignment: Text.AlignLeft
    verticalAlignment: Text.AlignVCenter
}
