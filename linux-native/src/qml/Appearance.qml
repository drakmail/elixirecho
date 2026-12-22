import QtQuick
import QtQuick.Controls

ScreenPage {
    id: appearance
    objectName: "appearance"
    full: true
    title: qsTr("Appearance")
    property var prefs: backend.profile.preferences || {}
    function set(key,value) { backend.run("pref",{key:key,value:value}) }
    ECard {
        width: parent.width
        EText { text: qsTr("Mode"); width: parent.width; px: 20; strong: true }
        Flow {
            width: parent.width
            spacing: 6
            Repeater {
                model: [["system","monitor",qsTr("System")],["light","sun",qsTr("Light")],["dark","moon",qsTr("Dark")]]
                delegate: EButton {
                    required property var modelData
                    width: Math.max(120,(parent.width-12)/3)
                    glyph: modelData[1]
                    text: modelData[2]
                    kind: (appearance.prefs.mode || "system") === modelData[0] ? "primary" : "soft"
                    onClicked: appearance.set("mode",modelData[0])
                }
            }
        }
        EText { text: qsTr("Theme"); width: parent.width; px: 20; strong: true }
        Grid {
            columns: 2
            spacing: 12
            width: parent.width
            Repeater {
                model: [["prairie",qsTr("Meadow")],["pop",qsTr("Pop")],["jardin",qsTr("Garden")],["terrasse",qsTr("Terrace")]]
                delegate: AbstractButton {
                    id: swatch
                    required property var modelData
                    readonly property var colors: look.themes[modelData[0]]
                    readonly property bool selected: (appearance.prefs.theme || "prairie") === modelData[0]
                    width: (parent.width-12)/2
                    height: 116
                    Accessible.name: modelData[1]
                    background: Rectangle {
                        radius: 18
                        color: swatch.colors.bg
                        border.width: swatch.selected || swatch.visualFocus ? 3 : 1
                        border.color: swatch.selected || swatch.visualFocus ? swatch.colors.primary : swatch.colors.line
                    }
                    contentItem: Item {
                        Rectangle { anchors.left: parent.left; anchors.leftMargin: 14; y: 15; width: parent.width*0.51; height: 24; radius: 12; bottomLeftRadius: 4; color: swatch.colors.bubbleTheirs }
                        Rectangle { anchors.right: parent.right; anchors.rightMargin: 14; y: 44; width: parent.width*0.59; height: 24; radius: 12; bottomRightRadius: 4; color: swatch.colors.bubbleMine }
                        EText { anchors.left: parent.left; anchors.leftMargin: 14; y: 78; width: parent.width-45; text: swatch.modelData[1]; strong: true; px: 16; color: swatch.colors.text; single: true }
                        EIcon { visible: swatch.selected; anchors.right: parent.right; anchors.rightMargin: 12; y: 79; glyph: "check"; size: 20; tint: swatch.colors.primary }
                    }
                    onClicked: appearance.set("theme",modelData[0])
                }
            }
        }
    }
    ECard {
        width: parent.width
        EText { text: qsTr("Accent colour"); width: parent.width; px: 20; strong: true }
        Flow {
            width: parent.width; spacing: 8
            Repeater {
                model: ["auto","bleuet","ocean","lagon","prairie","moutarde","abricot","coquelicot","framboise","lavande","ardoise"]
                delegate: EIconButton {
                    required property string modelData
                    fill: modelData === "auto" ? look.colors.surface3 : look.accents[modelData].primary
                    label: modelData === "auto" ? qsTr("Auto") : modelData
                    glyph: (appearance.prefs.accent || "auto") === modelData ? "check" : modelData === "auto" ? "palette" : ""
                    tint: modelData === "auto" ? look.colors.text : look.accents[modelData].onPrimary
                    onClicked: appearance.set("accent",modelData)
                }
            }
        }
        EOption { compact: true; text: qsTr("Discreet bubbles"); toggle: true; on: !!appearance.prefs.plain; onClicked: appearance.set("plain",!on) }
        EText { text: qsTr("Text size"); width: parent.width; px: 20; strong: true }
        Row {
            width: parent.width
            spacing: 6
            Repeater {
                model: [["s",14],["m",17],["l",20],["xl",23]]
                delegate: EButton {
                    required property var modelData
                    width: (parent.width-18)/4
                    text: "Aa"; px: modelData[1]
                    kind: (appearance.prefs.size || "m") === modelData[0] ? "primary" : "soft"
                    onClicked: appearance.set("size",modelData[0])
                }
            }
        }
    }
    ECard {
        width: parent.width
        EText { text: qsTr("Chat wallpaper"); width: parent.width; px: 20; strong: true }
        Flow {
            width: parent.width
            spacing: 8
            Repeater {
                model: [["auto",qsTr("Auto")],["prairie",qsTr("Meadow")],["lagon",qsTr("Lagoon")],
                        ["abricot",qsTr("Apricot")],["lavande",qsTr("Lavender")],["aube",qsTr("Dawn")],
                        ["ocean",qsTr("Ocean")],["sable",qsTr("Sand")],["menthe",qsTr("Mint")],["none",qsTr("None")]]
                delegate: AbstractButton {
                    id: wallButton
                    required property var modelData
                    width: (parent.width+8)/Math.max(2,Math.floor((parent.width+8)/106))-8
                    height: width*1.28
                    Accessible.name: modelData[1]
                    background: Rectangle {
                        color: look.colors.bg
                        radius: 16
                        border.width: 2
                        border.color: (appearance.prefs.wall || "auto") === wallButton.modelData[0] || wallButton.visualFocus ? look.colors.primary : "transparent"
                    }
                    contentItem: Item {
                        Wallpaper {
                            anchors.fill: parent; anchors.margins: 5
                            tile: 260
                            wall: wallButton.modelData[0] === "auto" ? look.wall : wallButton.modelData[0]
                        }
                        Rectangle {
                            anchors.bottom: parent.bottom
                            anchors.horizontalCenter: parent.horizontalCenter
                            anchors.bottomMargin: 10
                            width: parent.width-18; height: wallText.height+6
                            color: "#99000000"
                            radius: 9
                            EText {
                                id: wallText
                                anchors.centerIn: parent
                                width: parent.width-4; horizontalAlignment: Text.AlignHCenter
                                color: "#ffffff"; text: wallButton.modelData[1]; px: 13; strong: true
                            }
                        }
                    }
                    onClicked: appearance.set("wall",modelData[0])
                }
            }
        }
    }
}
