// アプリのアイコン(AppIcon)を描いて PNG に書き出す。原図は apps/ios/design/AppIcon.svg(同じ座標)。
// 使い方: swift apps/ios/scripts/render-app-icon.swift <出力ディレクトリ> [round|hex|cube]
//   cube(採用。2026-11-29 人間の決定): 鍵の箱(六角形を立方体に見せ、手前の辺が軸) / round: 鍵の頭は輪、終端は丸い点 / hex: 鍵の頭と終端も角丸の六角形
//   AppIcon.appiconset へは cube で書き出す: swift apps/ios/scripts/render-app-icon.swift apps/ios/GilKaxa/Theme/Assets.xcassets/AppIcon.appiconset cube
// 出力: AppIcon-1024.png(黒地に白い線)/ AppIcon-1024-dark.png(背景なし。iOS のダーク表示)/ AppIcon-1024-tinted.png(グレースケール。色付き表示)
//
// 意匠: 六角形の中に、鍵を抽象化した線画。軸は六角形の中心線。鍵の頭は輪、軸から左右に直角に折れる回路の線(右 2 本・左 1 本)が出て、終端に点(SoiKaxa のエンブレムと同じ語彙)。
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let size = 1024
// 線の太さは Ohar のアイコンと同じ比率(120 の枠で太い線 5・細い線 3)
let stroke: CGFloat = 1024 * 5 / 120
let thinStroke: CGFloat = 1024 * 3 / 120
let dot: CGFloat = 26
let style = CommandLine.arguments.count > 2 ? CommandLine.arguments[2] : "round"

/// 頂点が上下の六角形(外接円の半径 r)。cornerRadius > 0 なら角を丸める(塗り用)。
func hexagon(_ c: CGPoint, _ r: CGFloat, cornerRadius: CGFloat = 0) -> CGPath {
    let pts = (0..<6).map { i -> CGPoint in
        let a = (CGFloat(i) * 60 - 90) * .pi / 180
        return CGPoint(x: c.x + r * cos(a), y: c.y + r * sin(a))
    }
    let path = CGMutablePath()
    if cornerRadius == 0 {
        path.addLines(between: pts)
    } else {
        let mid = { (a: CGPoint, b: CGPoint) in CGPoint(x: (a.x + b.x) / 2, y: (a.y + b.y) / 2) }
        path.move(to: mid(pts[5], pts[0]))
        for i in 0..<6 { path.addArc(tangent1End: pts[i], tangent2End: pts[(i + 1) % 6], radius: cornerRadius) }
    }
    path.closeSubpath()
    return path
}

func draw(background: CGColor?, line: CGColor) -> CGImage {
    let cs = CGColorSpace(name: CGColorSpace.sRGB)!
    let ctx = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0, space: cs,
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    // SVG と同じ向き(原点は左上、y は下向き)
    ctx.translateBy(x: 0, y: CGFloat(size))
    ctx.scaleBy(x: 1, y: -1)
    if let bg = background {
        ctx.setFillColor(bg)
        ctx.fill(CGRect(x: 0, y: 0, width: size, height: size))
    }
    ctx.setStrokeColor(line)
    ctx.setFillColor(line)
    ctx.setLineWidth(stroke)
    ctx.setLineJoin(.round)
    ctx.setLineCap(.round)

    // 六角形(頂点が上下。中心 512,512、外接円の半径 360)
    ctx.addPath(hexagon(CGPoint(x: 512, y: 512), 360))
    ctx.strokePath()

    if style == "cube" {
        drawKeyBox(ctx)
        return ctx.makeImage()!
    }

    // 鍵(軸は六角形の中心線 x = 512。歯は左右に直角に折れる回路の線で、左右の釣り合いを取る)
    let kx: CGFloat = 512
    let hexStyle = style == "hex"
    if hexStyle {
        // 鍵の頭: 外と同じ向きの六角形。下の頂点から軸が伸びる
        ctx.addPath(hexagon(CGPoint(x: kx, y: 352), 98))
        ctx.strokePath()
    } else {
        ctx.strokeEllipse(in: CGRect(x: kx - 92, y: 346 - 92, width: 184, height: 184))
    }

    let key = CGMutablePath()
    key.move(to: CGPoint(x: kx, y: hexStyle ? 450 : 438))
    key.addLine(to: CGPoint(x: kx, y: 772))
    // 右の上: 長めに出て下へ折れる
    key.move(to: CGPoint(x: kx, y: 566))
    key.addLine(to: CGPoint(x: kx + 96, y: 566))
    key.addLine(to: CGPoint(x: kx + 96, y: 620))
    // 左: 短めに出て下へ折れる(右の 2 本の間の高さ)
    key.move(to: CGPoint(x: kx, y: 632))
    key.addLine(to: CGPoint(x: kx - 78, y: 632))
    key.addLine(to: CGPoint(x: kx - 78, y: 678))
    // 右の下: 短くまっすぐ
    key.move(to: CGPoint(x: kx, y: 712))
    key.addLine(to: CGPoint(x: kx + 66, y: 712))
    ctx.addPath(key)
    ctx.strokePath()

    // 終端の点
    for p in [CGPoint(x: kx, y: 772), CGPoint(x: kx + 96, y: 620), CGPoint(x: kx - 78, y: 678), CGPoint(x: kx + 66, y: 712)] {
        if hexStyle {
            ctx.addPath(hexagon(p, 31, cornerRadius: 7))
            ctx.fillPath()
        } else {
            ctx.fillEllipse(in: CGRect(x: p.x - dot, y: p.y - dot, width: dot * 2, height: dot * 2))
        }
    }
    return ctx.makeImage()!
}

/// 「鍵の箱」: 六角形を立方体として見せる(中心から 3 本の辺)。手前の縦の辺が鍵の軸を兼ね、
/// 上面(ふた)に鍵の頭(斜めから見た輪)、歯は左右の面の傾き(±30°)に沿って出て、面の上で下へ折れる。
func drawKeyBox(_ ctx: CGContext) {
    let c = CGPoint(x: 512, y: 512)
    let r: CGFloat = 360
    let ul = CGPoint(x: c.x - r * cos(.pi / 6), y: c.y - r / 2)
    let ur = CGPoint(x: c.x + r * cos(.pi / 6), y: c.y - r / 2)
    let bottom = CGPoint(x: c.x, y: c.y + r)
    // 面の水平方向(右の面は右下がり、左の面は左下がり)
    let right = CGVector(dx: cos(.pi / 6), dy: 0.5)
    let left = CGVector(dx: -cos(.pi / 6), dy: 0.5)
    func along(_ p: CGPoint, _ v: CGVector, _ len: CGFloat) -> CGPoint { CGPoint(x: p.x + v.dx * len, y: p.y + v.dy * len) }

    // 箱の奥の 2 辺(ふたの手前の縁)は細く
    ctx.setLineWidth(thinStroke)
    let lid = CGMutablePath()
    lid.move(to: ul); lid.addLine(to: c); lid.addLine(to: ur)
    ctx.addPath(lid)
    ctx.strokePath()

    // 鍵: 手前の縦の辺 = 軸(箱の底の頂点まで)
    ctx.setLineWidth(stroke)
    let key = CGMutablePath()
    // 頭: ふたの上の輪(等角図の円 = 横長の楕円。幅 : 高さ = √3 : 1)と、輪から中心への首
    // 輪の中心は、ふたの内側(外の太い線と手前の細い線の内のり。上 176.6〜下 497.2)の中央より少し下
    let bowCenter = CGPoint(x: c.x, y: c.y - 172)
    let bw: CGFloat = 236, bh = bw / sqrt(3)
    key.addEllipse(in: CGRect(x: bowCenter.x - bw / 2, y: bowCenter.y - bh / 2, width: bw, height: bh))
    key.move(to: CGPoint(x: c.x, y: bowCenter.y + bh / 2))
    key.addLine(to: bottom)
    // 右の上: 右の面に沿って長めに出て下へ
    let r1 = along(CGPoint(x: c.x, y: 558), right, 104)
    key.move(to: CGPoint(x: c.x, y: 558)); key.addLine(to: r1); key.addLine(to: CGPoint(x: r1.x, y: r1.y + 52))
    // 左: 左の面に沿って短めに出て下へ
    let l1 = along(CGPoint(x: c.x, y: 632), left, 84)
    key.move(to: CGPoint(x: c.x, y: 632)); key.addLine(to: l1); key.addLine(to: CGPoint(x: l1.x, y: l1.y + 46))
    // 右の下: 右の面に沿って短く
    let r2 = along(CGPoint(x: c.x, y: 708), right, 70)
    key.move(to: CGPoint(x: c.x, y: 708)); key.addLine(to: r2)
    ctx.addPath(key)
    ctx.strokePath()

    for p in [CGPoint(x: r1.x, y: r1.y + 52), CGPoint(x: l1.x, y: l1.y + 46), r2] {
        ctx.fillEllipse(in: CGRect(x: p.x - dot, y: p.y - dot, width: dot * 2, height: dot * 2))
    }
}

func write(_ img: CGImage, _ path: String) {
    let url = URL(fileURLWithPath: path) as CFURL
    let dest = CGImageDestinationCreateWithURL(url, UTType.png.identifier as CFString, 1, nil)!
    CGImageDestinationAddImage(dest, img, nil)
    guard CGImageDestinationFinalize(dest) else { fatalError("書き出しに失敗: \(path)") }
}

let out = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "."
let black = CGColor(srgbRed: 0.055, green: 0.055, blue: 0.063, alpha: 1)   // #0E0E10
let white = CGColor(srgbRed: 0.961, green: 0.961, blue: 0.969, alpha: 1)   // #F5F5F7
write(draw(background: black, line: white), out + "/AppIcon-1024.png")
write(draw(background: nil, line: white), out + "/AppIcon-1024-dark.png")
write(draw(background: black, line: CGColor(gray: 1, alpha: 1)), out + "/AppIcon-1024-tinted.png")
print("ok")
