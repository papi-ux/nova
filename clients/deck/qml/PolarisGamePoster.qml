import QtQuick

Rectangle {
    id: cover
    required property string title
    required property string gameId
    color: "#2A2840"

    FontLoader {
        id: face
        // The ordinary binary embeds the same Inter face that Android loads.
        // Source-directory Library views can also open it directly.
        source: Qt.resolvedUrl(".").toString().startsWith("file:")
            ? Qt.resolvedUrl("../../../app/src/main/res/font/polaris_cover_bold.ttf")
            : "qrc:/polaris/covers/polaris_cover_bold.ttf"
    }
    Image {
        id: mark
        objectName: "poster-mark-" + cover.gameId
        source: "artwork/logo-polaris.svg"
        width: cover.width * 0.28
        height: width * 649.6 / 713.3
        x: name.effectiveHorizontalAlignment === Text.AlignRight ? cover.width * 0.9 - width : cover.width * 0.1
        y: cover.height * 56 / 600
        sourceSize.width: Math.max(1, Math.ceil(width * Screen.devicePixelRatio))
        fillMode: Image.PreserveAspectFit
    }
    Rectangle {
        objectName: "poster-rule-" + cover.gameId
        color: "#7C73FF"
        visible: name.text.trim().length > 0
        x: name.effectiveHorizontalAlignment === Text.AlignRight ? cover.width * 0.9 - width : cover.width * 0.1
        y: name.y + name.height - name.contentHeight - cover.height * 22 / 600 - height
        width: cover.width * 0.09
        height: cover.height * 0.005
    }
    Text {
        id: name
        objectName: "poster-title-" + cover.gameId
        x: cover.width * 0.1
        y: mark.y + mark.height + cover.height * 0.07
        width: cover.width * 0.8
        height: Math.max(1, cover.height * 0.775 - y)
        text: cover.title
        color: "#C8D6E5"
        textFormat: Text.PlainText
        font.family: face.name
        font.weight: Font.Bold
        font.pixelSize: Math.max(1, Math.round(cover.width * 0.13))
        font.letterSpacing: -font.pixelSize * 0.025
        fontSizeMode: Text.Fit
        minimumPixelSize: 1
        verticalAlignment: Text.AlignBottom
        wrapMode: Text.Wrap
    }
}
