# sabase-plugin-maker

スマートグラス「SABERA」で動くものを、**ことばで頼むと AI（Claude）が作ってくれる**機能を、Android / iOS のアプリに足すライブラリです。

「サイコロを振りたい」「近くの観光スポットを一覧で見たい」のように頼むと、Claude がグラス用のプログラム（HTML と JavaScript）を書き、動かして確かめ、直してから完成させます。できたものは、そのままグラスで使えます。

[sabase](https://github.com/takashicompany/sabase)と組み合わせて使います。sabase は、HTML と JavaScript で書いたページから SABERA のグラスを操作できるようにするライブラリです。

jig.jp・Anthropic 公式のものではありません。

## 何ができるか

- 文で頼むと、Claude がグラス用のプログラムを作る。あとから「ここを直して」と頼める
- グラスのマイクに話して頼む（声を文字にする。Speechmatics を使う）
- 作っている途中で、Claude が自分で動かして確かめる（エラーや、グラスの決まりに合わない使い方を見つけて直す）
- 直すたびに版が残り、前の版に戻せる
- いくつも同時に作れる。アプリが落ちても、次に開くと続きから進む

このライブラリが持つのは機能だけです。頼む画面や一覧などの見た目は、組み込むアプリが作ります。

## 必要なもの

- sabase を組み込んだアプリ（Android 12 以上 / iOS 18.2 以上）
- Claude の API キー（https://console.anthropic.com/ ）。利用料がかかります
- 声で頼む場合は、Speechmatics の API キー

キーはこのリポジトリに入っていません。アプリの利用者が入れるか、アプリを作る人が自分のキーを渡します。

## 使い方

sabase を始めるときに渡します。

```kotlin
val maker = PluginMaker()
SabaseAndroid.start(this, extensions = listOf(maker))
```

頼んで、できたものを動かします。

```kotlin
val project = maker.service.createProject()
maker.service.send(project.id, "サイコロを振りたい")            // Claude が作る。進み具合は maker.service.live
val plugin = maker.host.storedPlugin(maker.service.storeId(project.id))
// 画面に PluginWebView(plugin) を置くと、グラスで動く
```

## もっと詳しく

- docs/reference.md — API の一覧、Claude とのやりとりの決まり、試しに動かす仕組み、保存、ビルドとテスト

## ライセンス

MIT（LICENSE）。
