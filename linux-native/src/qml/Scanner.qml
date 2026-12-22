import QtQuick
import QtMultimedia

Item {
    id: scanner
    implicitHeight: Math.min(320,width*0.75)
    CaptureSession {
        camera: Camera { id: camera; active: true }
        videoOutput: view
    }
    VideoOutput { id: view; anchors.fill: parent; fillMode: VideoOutput.PreserveAspectCrop; clip: true }
    EText {
        anchors.centerIn: parent
        visible: !!camera.error || !camera.active
        width: parent.width
        horizontalAlignment: Text.AlignHCenter
        text: camera.error ? qsTr("Camera unavailable. Choose a QR image or paste the link.") : qsTr("Starting camera…")
    }
    Component.onCompleted: backend.scanCamera(view.videoSink)
    Component.onDestruction: backend.scanCamera(null)
}
