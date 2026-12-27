import SwiftUI

struct BubbleShape: Shape {
    var mine: Bool
    var first = true
    var last = true

    func path(in rect: CGRect) -> Path {
        let w = rect.width
        let h = rect.height
        let r = min(16, w / 2, h / 2)
        let top = first ? r : min(7, r)
        let bottom = min(8, r)
        // Draw the incoming shape once. The tail extends into the margin, outside the text insets.
        var path = Path()
        path.move(to: CGPoint(x: top, y: 0))
        path.addArc(tangent1End: CGPoint(x: w, y: 0), tangent2End: CGPoint(x: w, y: h), radius: r)
        path.addArc(tangent1End: CGPoint(x: w, y: h), tangent2End: CGPoint(x: 0, y: h), radius: r)
        if last {
            path.addLine(to: CGPoint(x: 13, y: h))
            path.addQuadCurve(to: CGPoint(x: 4, y: h - 2.5), control: CGPoint(x: 7, y: h))
            path.addQuadCurve(to: CGPoint(x: -5, y: h), control: CGPoint(x: 1, y: h))
            path.addQuadCurve(to: CGPoint(x: 0, y: h - 10), control: CGPoint(x: 0, y: h - 3))
        } else {
            path.addArc(tangent1End: CGPoint(x: 0, y: h), tangent2End: .zero, radius: bottom)
        }
        path.addArc(tangent1End: .zero, tangent2End: CGPoint(x: w, y: 0), radius: top)
        path.closeSubpath()
        return path.applying(
            CGAffineTransform(translationX: mine ? rect.maxX : rect.minX, y: rect.minY)
                .scaledBy(x: mine ? -1 : 1, y: 1))
    }
}

extension View {
    func messageBubble(_ p: Palette, mine: Bool, first: Bool = true, last: Bool = true) -> some View {
        padding(.vertical, 7).padding(.horizontal, 11)
            .foregroundStyle(mine ? p.onMine : p["on-bubble-theirs"])
            .background(mine ? p.mine : p["bubble-theirs"], in: BubbleShape(mine: mine, first: first, last: last))
    }
}

// Let the longest line set the bubble width, then give the quote and footer that same width.
struct BubbleStack: Layout {
    var spacing: CGFloat = 5

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let ideal = subviews.map { $0.sizeThatFits(.unspecified).width }.max() ?? 0
        let width = min(ideal, proposal.width ?? ideal)
        let fit = ProposedViewSize(width: width, height: nil)
        let height = subviews.reduce(0) { $0 + $1.sizeThatFits(fit).height }
        return CGSize(width: width, height: height + CGFloat(max(0, subviews.count - 1)) * spacing)
    }
    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let fit = ProposedViewSize(width: bounds.width, height: nil)
        var y = bounds.minY
        for view in subviews {
            view.place(at: CGPoint(x: bounds.minX, y: y), anchor: .topLeading, proposal: fit)
            y += view.sizeThatFits(fit).height + spacing
        }
    }
}

extension Attachment {
    var thumbnailImage: NSImage? {
        guard let encoded = thumb?.split(separator: ",").last, let data = Data(base64Encoded: String(encoded))
        else { return nil }
        return NSImage(data: data)
    }
}

extension Chat {
    func author(_ sender: String?, _ senderID: String?) -> String {
        guard group else { return title }
        if let senderID, let person = people?.first(where: { $0.id == senderID }) { return person.name }
        if let sender, !sender.isEmpty { return sender }
        return L("Member")
    }
}

struct QuotePreview: View {
    @Environment(\.palette) private var p
    @Environment(Messenger.self) private var model
    let quote: MessageQuote
    let chat: Chat
    var mine = false
    var editing = false

    private var author: String {
        if editing { return L("Edit message") }
        if quote.id == nil { return L("Reply", context: "quote") }
        if quote.mine { return model.data.name ?? L("You") }
        return chat.author(quote.sender, quote.senderID)
    }
    private var preview: String {
        if quote.id == nil { return L("Message unavailable") }
        if quote.deleted { return L("Message deleted") }
        if !quote.text.trimmed.isEmpty {
            return quote.text.split(whereSeparator: \.isNewline).joined(separator: " ")
        }
        if let file = quote.file { return file.voice ? L("Voice message") : file.name }
        return L("Message")
    }
    var body: some View {
        let accent = mine ? p.meta(true) : editing ? p.primary : p.nameColor(author)
        let size = max(13, p.size - 1)
        HStack(spacing: 7) {
            if !quote.deleted, let file = quote.file {
                if let image = file.thumbnailImage {
                    Image(nsImage: image).resizable().scaledToFill().frame(width: 32, height: 32)
                        .clipShape(RoundedRectangle(cornerRadius: 4))
                } else {
                    Icon(file.voice ? "mic" : "file", 20).foregroundStyle(accent)
                }
            }
            VStack(alignment: .leading, spacing: 0) {
                Text(author).font(.system(size: size, weight: .medium)).foregroundStyle(accent)
                Text(preview).font(.system(size: size)).italic(quote.deleted)
            }.lineLimit(1)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.leading, 9).padding(.trailing, 7).padding(.vertical, 4)
        .background(accent.opacity(p.dark ? 0.14 : 0.09))
        .overlay(alignment: .leading) { accent.frame(width: 3) }
        .clipShape(RoundedRectangle(cornerRadius: 6))
        .contentShape(Rectangle())
    }
}

struct QuoteLink: View {
    @Environment(Messenger.self) private var model
    let quote: MessageQuote
    let chat: Chat
    var mine = false
    var body: some View {
        let preview = QuotePreview(quote: quote, chat: chat, mine: mine)
        if let id = quote.id, !quote.deleted {
            Button {
                model.jump(to: id, in: chat)
            } label: {
                preview
            }
            .buttonStyle(.plain).help(L("Go to message"))
        } else {
            preview
        }
    }
}

// Fit the optional trailing timestamp beside the last text line or reaction, wrapping if necessary.
struct MessageFooter: Layout {
    var lastLineEnd: CGFloat?
    var withTime = true

    private func layout(_ children: Subviews, width: CGFloat, origin: CGPoint = .zero, place: Bool = false)
        -> CGSize
    {
        let proposal = ProposedViewSize(width: width.isFinite ? width : nil, height: nil)
        var x: CGFloat = 0
        var y: CGFloat = 0
        var rowHeight: CGFloat = 0
        var widest: CGFloat = 0
        for child in children.dropLast(withTime ? 1 : 0) {
            let size = child.sizeThatFits(proposal)
            if x > 0, x + 4 + size.width > width {
                y += rowHeight + 4
                x = 0
                rowHeight = 0
            }
            if x > 0 { x += 4 }
            if place {
                child.place(at: CGPoint(x: origin.x + x, y: origin.y + y), anchor: .topLeading, proposal: proposal)
            }
            x += size.width
            widest = max(x, widest)
            rowHeight = max(rowHeight, size.height)
        }
        guard withTime, let time = children.last else { return CGSize(width: widest, height: y + rowHeight) }
        let stamp = time.sizeThatFits(.unspecified)
        let ideal = x + 11 + stamp.width
        let end = min(lastLineEnd ?? x, x)
        let extra = end + 11 + stamp.width > width ? stamp.height + 1 : 0
        let height = y + max(rowHeight, stamp.height) + extra
        if place {
            time.place(
                at: CGPoint(x: origin.x + width, y: origin.y + height), anchor: .bottomTrailing,
                proposal: .unspecified)
        }
        return CGSize(width: width.isFinite ? width : ideal, height: height)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        layout(subviews, width: proposal.width ?? .infinity)
    }
    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        _ = layout(subviews, width: bounds.width, origin: bounds.origin, place: true)
    }
}
