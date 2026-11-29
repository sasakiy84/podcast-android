package io.github.sasakiy84.podcast

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Opt-in screen catalog for visual review, not an automated image comparison. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "ja-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenCapture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val directory =
        File(requireNotNull(System.getProperty("podcast.screenshotDir")), "all-screens")
    private val titles =
        listOf(
            "MORNING\nNOTES",
            "TECH\nTABLE",
            "WORLD\nNEWS",
            "DEEP\nBREATH",
            "ENGLISH",
            "WEEKLY",
            "DESIGN",
            "SCIENCE",
            "DAILY",
        )
    private val shows =
        titles.mapIndexed { i, title ->
            Podcast(
                "https://example.org/feed/$i",
                listOf(
                    "朝のノート",
                    "技術のテーブル",
                    "世界のニュース",
                    "深呼吸ラジオ",
                    "English Daily",
                    "今週の話",
                    "デザインの時間",
                    "科学の窓",
                    "日々のこと",
                )[i],
                "音の便り",
                artwork(title, i),
                "日々の小さな発見を、ゆっくり話す番組です。毎週、新しいエピソードをお届けします。",
                website = "https://example.org/show/$i",
            )
        }
    private val episodes =
        listOf("静かな朝のつづき", "小さな習慣を見つける", "技術と暮らしの接点", "世界のニュースを振り返る", "週末のコーヒー", "言葉を学ぶ楽しさ")
            .mapIndexed { i, title ->
                Episode(
                    "episode-$i",
                    shows[if (i < 2) 0 else i - 1].feedUrl,
                    title,
                    "https://example.org/$i.mp3",
                    "コーヒーを淹れながら、今日の予定を考えます。\n\n今回のテーマは、毎日の暮らしにある小さな発見。最近の出来事や読んだ本についても話しています。",
                    1_793_491_200_000L - i * 86_400_000L,
                    (30 + i * 7) * 60_000L,
                    chapters =
                        if (i == 0)
                            listOf(
                                EpisodeChapter(0, "はじめに"),
                                EpisodeChapter(222_000, "暮らしと習慣"),
                                EpisodeChapter(600_000, "今日の本"),
                            )
                        else emptyList(),
                )
            }
    private val queues =
        listOf(
            PlaybackQueue(
                "news",
                "ニュース",
                episodes.filterIndexed { i, _ -> i != 1 }.take(3).map { it.id },
            ),
            PlaybackQueue("tech", "技術", listOf(episodes[2].id)),
            PlaybackQueue("english", "英語学習"),
        )
    private val library =
        Library(
            shows,
            episodes,
            progress =
                mapOf(
                    episodes[0].id to ListeningProgress(120_000, episodes[0].durationMs),
                    episodes[1].id to
                        ListeningProgress(episodes[1].durationMs, episodes[1].durationMs, true),
                ),
            downloads =
                mapOf(
                    episodes[0].id to EpisodeDownload(1, DownloadStatus.Complete, 100),
                    episodes[2].id to EpisodeDownload(2, DownloadStatus.Running, 42),
                ),
            queues = queues,
            queueRules =
                listOf(QueueRule("news", shows[0].feedUrl, "朝,暮らし", "広告", autoDownload = true)),
            autoDownloadFeeds = setOf(shows[0].feedUrl),
        )
    private val base =
        PodcastUiState(
            library = library,
            playback =
                PlaybackUi(
                    episodes[0].id,
                    true,
                    positionMs = 120_000,
                    durationMs = episodes[0].durationMs,
                    connected = true,
                ),
        )
    private val ui = mutableStateOf(base)

    @Test
    fun captureLightScreens(): Unit {
        captureBrandIcons(compose.activity, File(directory.parentFile, "branding.png"))
        captureAll("light")
    }

    @Test
    @Config(qualifiers = "ja-w360dp-h800dp-night")
    fun captureDarkScreens(): Unit = captureAll("dark")

    @Test
    fun captureSettingsLight(): Unit {
        compose.setContent {
            SettingsPage(base.copy(wifiOnly = true, refreshHours = 6), {}, {}, {}, {})
        }
        screenshot("light", "49-settings")
    }

    @Test
    @Config(qualifiers = "ja-w360dp-h800dp-night")
    fun captureSettingsDark(): Unit {
        compose.setContent {
            SettingsPage(base.copy(wifiOnly = true, refreshHours = 6), {}, {}, {}, {})
        }
        screenshot("dark", "49-settings")
    }

    @Test
    @Config(qualifiers = "ja-w320dp-h640dp")
    fun captureLibraryWithLargeText(): Unit {
        org.robolectric.RuntimeEnvironment.setFontScale(1.5f)
        compose.setContent { PodcastApp(base) }
        compose.runOnIdle {
            captureScreen(compose.activity, File(directory.parentFile, "library-large-text.png"))
        }
    }

    private fun captureAll(theme: String): Unit {
        compose.setContent { PodcastApp(ui.value) }
        fun shot(name: String): Unit = screenshot(theme, name)
        fun tab(name: String): Unit {
            compose.onNodeWithContentDescription("タブ: $name").performClick()
        }
        fun text(label: String): Unit {
            compose
                .onNode(hasText(label) and !hasContentDescription("エピソード詳細:", substring = true))
                .performClick()
        }
        fun icon(label: String): Unit {
            compose.onNodeWithContentDescription(label).performClick()
        }
        fun replace(value: PodcastUiState): Unit {
            compose.runOnIdle { ui.value = value }
            compose.waitForIdle()
        }

        shot("01-library")
        replace(base.copy(playback = PlaybackUi()))
        tab("エピソード")
        shot("52-no-player")
        replace(base.copy(playback = PlaybackUi(), message = "更新しました。"))
        shot("54-no-player-message")
        replace(base)
        tab("ポッドキャスト")
        replace(base.copy(podcastSort = PodcastSort.Updated))
        shot("43-updated-order")
        replace(base.copy(refreshing = true, refreshCompleted = 4, refreshTotal = 9))
        shot("44-refresh-progress")
        replace(base)
        icon("番組一覧のメニュー")
        shot("37-opml-menu")
        text("設定")
        icon(shows[0].title)
        shot("02-podcast-details")
        replace(
            base.copy(
                library =
                    library.copy(
                        podcasts =
                            listOf(
                                shows[0].copy(
                                    description =
                                        (1..12).joinToString("\n") {
                                            "番組の紹介 $it。日々の暮らしについてゆっくり話します。"
                                        }
                                )
                            ) + shows.drop(1)
                    )
            )
        )
        shot("50-description-collapsed")
        text("全文を表示")
        shot("51-description-expanded")
        replace(base)
        text("購読元")
        shot("38-podcast-source")
        icon("購読元を閉じる")
        text("再生速度 1.0×")
        shot("39-podcast-speed")
        text("完了")
        replace(base.copy(podcastOptions = mapOf(shows[0].feedUrl to PodcastOptions(true, 45, 30))))
        icon("番組の設定")
        shot("45-podcast-settings")
        text("保存")
        replace(base)
        icon("購読を解除")
        shot("03-unsubscribe-confirmation")
        text("キャンセル")
        icon("一覧に戻る")

        tab("エピソード")
        text("すべて")
        shot("04-episodes")
        text("未再生")
        shot("05-unplayed")
        text("ダウンロード")
        shot("06-downloads")
        replace(
            base.copy(library = library.copy(favorites = setOf(episodes[0].id, episodes[2].id)))
        )
        compose.onNodeWithText("お気に入り").performScrollTo().performClick()
        shot("40-favorites")
        replace(
            base.copy(
                library =
                    library.copy(
                        historyIds = listOf(episodes[2].id, episodes[0].id, episodes[1].id)
                    )
            )
        )
        compose.onNodeWithTag("episode-filters").performScrollToNode(hasText("再生履歴"))
        text("再生履歴")
        shot("47-listening-history")
        compose.onNodeWithTag("episode-filters").performScrollToNode(hasText("ダウンロード"))
        compose.onNodeWithText("ダウンロード").performClick()
        replace(base)
        compose.onNodeWithContentDescription("エピソード詳細: ${episodes[0].title}").performTouchInput {
            swipeLeft()
        }
        shot("41-swipe-left")
        compose.onNodeWithContentDescription("エピソード詳細: ${episodes[2].title}").performTouchInput {
            swipeRight()
        }
        shot("42-swipe-right")
        icon("キューに追加: ${episodes[2].title}")
        icon("エピソード詳細: ${episodes[0].title}")
        shot("07-episode-details")
        icon("コピーする項目")
        shot("48-copy-menu")
        text("タイトルをコピー")
        icon("キューに追加・編集")
        shot("08-queue-membership")
        text("完了")

        tab("キュー")
        shot("09-queues")
        text("キューを作成")
        shot("10-create-queue")
        text("キャンセル")
        text("ニュース")
        shot("11-queue-details")
        icon("キューのメニュー")
        shot("53-queue-menu")
        text("名前を変更")
        shot("12-rename-queue")
        text("キャンセル")
        icon("キューのメニュー")
        text("キューを削除")
        shot("13-delete-queue-confirmation")
        text("キャンセル")
        compose.onNodeWithContentDescription("エピソード詳細: ${episodes[0].title}").performTouchInput {
            longClick()
        }
        shot("14-queue-episode-menu")
        text("下へ移動")
        icon("キューのメニュー")
        text("自動追加ルール")
        shot("15-queue-automatic-addition")
        icon("自動追加ルールを編集")
        shot("16-edit-rule")
        text("キャンセル")
        tab("ポッドキャスト")
        icon(shows[0].title)
        compose.onNodeWithText("キューへの自動追加").performScrollTo().performClick()
        shot("18-rule-podcast-picker")
        text("技術")
        shot("17-new-rule")
        text("キャンセル")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        tab("キュー")
        icon("キュー一覧に戻る")
        text("英語学習")
        shot("19-empty-queue-details")

        tab("ポッドキャスト")
        icon("プレーヤーを開く")
        compose.onNodeWithContentDescription("再生位置").assertIsDisplayed()
        compose.onNodeWithContentDescription("ダウンロード").assertDoesNotExist()
        shot("20-player")
        text("チャプター")
        shot("46-player-chapters")
        text("再生中")
        icon("再生速度 1.0×")
        shot("21-playback-speed")
        text("1.5×")
        icon("その他の操作")
        shot("22-player-menu")
        text("再生済みにする")
        text("詳細")
        shot("23-player-details")
        text("再生中")
        replace(base.copy(playback = base.playback.copy(playing = false)))
        shot("24-player-paused")
        replace(base.copy(playback = base.playback.copy(buffering = true)))
        shot("25-player-buffering")
        icon("プレーヤーを閉じる")
        replace(base)

        tab("検索")
        shot("26-search")
        compose.onNodeWithText("番組名・キーワード").performTextInput("暮らし")
        replace(
            base.copy(
                searched = true,
                results =
                    shows.take(3).map { PodcastCandidate(it.copy(feedUrl = "${it.feedUrl}/found")) },
            )
        )
        shot("27-search-results")
        text("URLから登録")
        compose
            .onNodeWithText("番組URL・RSS URL")
            .performTextReplacement("https://open.spotify.com/show/example")
        shot("28-url-input")
        replace(
            base.copy(
                searched = true,
                results =
                    listOf(
                        PodcastCandidate(
                            shows[0].copy(feedUrl = "${shows[0].feedUrl}/found"),
                            "Spotify の番組候補 · Apple Podcasts",
                        )
                    ),
            )
        )
        shot("29-url-candidate")
        replace(base.copy(searching = true))
        shot("30-search-loading")
        replace(base.copy(searched = true, searchError = "接続できませんでした。時間をおいて再度お試しください。"))
        shot("31-search-error")
        replace(base.copy(searched = true))
        shot("32-search-no-results")

        replace(PodcastUiState())
        tab("ポッドキャスト")
        shot("33-empty-library")
        tab("エピソード")
        shot("34-empty-episodes")
        text("ダウンロード")
        shot("35-empty-downloads")
        tab("キュー")
        shot("36-empty-queues")
    }

    private fun artwork(title: String, index: Int): String {
        val file = File(directory, "fixtures/$index.png")
        check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(
            listOf(
                0xFF123954.toInt(),
                0xFF15303F.toInt(),
                0xFFAA262C.toInt(),
                0xFFE8AD60.toInt(),
                0xFF40855E.toInt(),
            )[index % 5]
        )
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = 52f
                typeface = Typeface.DEFAULT_BOLD
            }
        title.split('\n').forEachIndexed { i, line ->
            canvas.drawText(line, 30f, 150f + i * 62f, paint)
        }
        paint.alpha = 90
        paint.strokeWidth = 3f
        canvas.drawLine(30f, 320f, 370f, 320f, paint)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return file.toURI().toString()
    }

    private fun screenshot(theme: String, name: String): Unit {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        val target = File(directory, "$theme/$name.png")
        check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
        compose.runOnIdle { captureScreen(compose.activity, target) }
    }
}
