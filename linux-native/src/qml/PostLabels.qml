import QtQuick

QtObject {
    readonly property var categories: [
        ["news","📰",qsTr("News"),"#3b82f6"],
        ["opinion","💬",qsTr("Opinion"),"#8b5cf6"],
        ["humour","😄",qsTr("Humour"),"#f59e0b"],
        ["photo","📷",qsTr("Photo"),"#ec4899"],
        ["question","❓",qsTr("Question"),"#14b8a6"],
        ["good","🎉",qsTr("Good news"),"#22c55e"],
        ["help","🤝",qsTr("Help"),"#f97316"]
    ]
    readonly property var words: [
        ["insightful","💡",qsTr("Insightful")],["funny","😄",qsTr("Funny")],
        ["touching","💛",qsTr("Touching")],["useful","🧰",qsTr("Useful")],
        ["aggressive","😠",qsTr("Aggressive")],["dubious","🤨",qsTr("Dubious")]
    ]
    readonly property var reasons: [
        ["minors",qsTr("Harm to minors")],["prostitution",qsTr("Prostitution")],
        ["weapons",qsTr("Weapons")],["fraud",qsTr("Fraud")],
        ["harassment",qsTr("Harassment")],["spam",qsTr("Spam")],["other",qsTr("Other")]
    ]
    function type(key) { return categories.find(c => c[0] === key) || categories[0] }
    function word(key) { return words.find(w => w[0] === key) || ["","💭",qsTr("Opinion")] }
    function reason(key) { return reasons.find(r => r[0] === key)?.[1] || qsTr("Other") }
}
