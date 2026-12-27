import QtQuick

Rectangle {
    id: card
    property int inset: 20
    property alias spacing: body.spacing
    default property alias contents: body.data
    implicitHeight: body.implicitHeight + 2*inset
    color: look.colors.surface
    radius: 28
    Column {
        id: body
        x: card.inset
        y: card.inset
        width: Math.max(0, card.width-2*card.inset)
        spacing: 12
    }
}
