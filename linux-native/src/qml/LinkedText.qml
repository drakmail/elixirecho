import QtQuick
import QtQuick.Controls

EText {
    id: line
    required property string content
    property bool allowLinks: true
    readonly property var parsed: allowLinks ? backend.linkedText(content) : ({})
    readonly property bool linked: !!parsed.links
    text: linked ? parsed.markup : content
    textFormat: linked ? Text.StyledText : Text.PlainText
    linkColor: color
    onLinkActivated: index => {
        const link = parsed.links?.[Number(index)]
        if (!link) return
        if (link.invite)
            backend.run("inspect",{text:link.href})
        else
            line.ApplicationWindow.window.show("webLink",link)
    }
    HoverHandler {
        enabled: line.linked
        cursorShape: line.hoveredLink ? Qt.PointingHandCursor : Qt.ArrowCursor
    }
}
