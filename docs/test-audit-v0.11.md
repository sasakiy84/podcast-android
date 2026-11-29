# v0.11.0 のテスト監査

v0.11.0 の Kotlin テスト198メソッドを確認した。うち194件は通常の回帰テスト、4件は明示実行する画面撮影だった。各テストを外した場合に見逃す不具合を、入力、通る実装、観測する結果から判断した。

通常実行から33件を削除・統合した。端末内のデータを失う操作、通信やバックグラウンド処理の増加、再生位置の消失、画面から操作できなくなる不具合は、実際の保存先や操作経路を通すケースで検証する。

## 削除・統合したメソッド

| 元のテスト | 判断と検証先 |
| --- | --- |
| `AppNavigationTest.completedQueueDoesNotRestartItsPreviouslyPlayedPrefix` | 動的プロキシがプレイリストの再設定を拒む検査を削除。`PlaybackCommandsTest.queueCompletionUsesDefaultThenOtherQueuesAndStopsWithoutReplaying` は実 ExoPlayer で完了後に再同期し、再生済みの回に戻らないことを確認する。 |
| `AppNavigationTest.queueMembershipCanBeToggledByItsLabel` | キュー名を押して追加する経路は `LibraryFeatureUiTest.archiveSearchAndUndoUseTheRealViewModelAndRestoreEveryQueue` が実 ViewModel とDBまで通す。 |
| `AppNavigationTest.playerFollowsTheFingerBeforeSettlingClosed` | 指に追従する開閉を一度のプレーヤー操作で確認する `PlayerPolishTest.playerFollowsVerticalDragsBeforeSettlingOpenAndClosed` に統合した。 |
| `AudioNormalizationIntegrationTest.analysisCacheRejectsReplacedFilesAndWorkerNeverNeedsNetwork` | ファイルが変わった際の解析再開を `unparseableDownloadIsNotRetriedUntilTheFileChanges` に移した。充電・電池・回線の制約と設定を切った際のジョブ取消は、保存音声が解析される流れの中で確認する。 |
| `EpisodeFeaturesTest.skipOptionsPersistIndependentlyAndDoNotOverwriteResumedPositions` | 設定値を読み戻して開始位置の補助関数に渡すケースを削除。明示シーク、自動送り、再生済み回の再生と番組をまたぐスキップ設定は `PlaybackCommandsTest` と `automaticSkipsHandleAdvancedQueuePositionsAndRespectPausedOrExplicitPositions` で確認する。 |
| `EpisodeFeaturesTest.seekingRestoredIdleAndPausedPlayersPreparesWithoutStartingPlayback` | 復元直後の未準備な音声を、停止したままシークして準備できることを `PlaybackCommandsTest.explicitChaptersPreservePauseAndOverrideStartSkipWhenChangingEpisode` に移した。 |
| `EpisodeNavigationTest.episodeRowsExposeOnlyThePlayButton` | 子ノードのクリック数は、行が操作しやすいかを保証しないため削除。長押しからの取得・コピー、キューでの移動・削除は各操作のテストで確認する。行の構成とキューメニューの項目は画面レビューで確認できる。 |
| `FeedParserTest.htmlIsNotMistakenForAFeed` | HTMLをフィードとして保存する不具合は `PodcastHttpTest.conditionalRefreshSurvivesRestartAndFailedResponsesCannotPoisonTheCache` が実HTTP応答から確認する。 |
| `FeedParserTest.invalidDurationsDoNotCreateNegativeOrInfiniteProgress` | 補助関数への直接入力をRSSサンプルに統合。時・分・秒と小数が混在する有効値と、総時間を異常に大きくしうる無限大を確認する。 |
| `FeedParserTest.credentialsAndLocalSchemesCannotBeUsedAsSubscriptionUrls` | 同じURL検証を通る `PodcastOpmlTest.rejectsUnsupportedAndRelativeUrlsButKeepsOtherSubscriptions` が認証情報付き・ローカル・不正URLを確認する。リダイレクト先のローカルファイル拒否はHTTPテストで確認する。 |
| `LoudnessNormalizerTest.analyzedLoudnessAppliesFromTheFirstFrameAndBrighterTargetAddsTwoDb` | 初フレームの補正と「大きめ」の差を、実音声プロセッサが番組間で補正を切り替える `sourceMetadataResetsGainBeforeTheNextEpisodeIsRendered` に統合した。 |
| `PlaybackQueueTest.oneEpisodeCanBelongToMultipleQueuesWithoutDuplicates` | `AppNavigationTest.quickAddIsIdempotentAndPersistsItsDefaultQueue` で実リポジトリから繰り返し追加し、追加先を切り替えた後も両方に1件ずつ残ることを確認する。 |
| `PlaybackQueueTest.automaticDownloadsAreDeduplicatedAcrossRulesAndPodcastSettings` | 番組設定とキュールールが同時に一致しても、各回の取得要求が1件になることを `PodcastDownloadsTest.refreshAutomatesNewReleasesButStillListsPreviouslyUnseenArchiveEpisodes` に統合。複数ルールと手動の重複は同クラスの `automaticDownloadsUseOneSharedRequestAndManualRemovalPreventsRedownloading` で、再生済みの予約削除は `LibraryUndoTest` で確認する。 |
| `PlaybackQueueTest.activePlaybackKeepsCurrentAudioButDropsOtherCompletedEpisodes` | ID一覧の補助関数を直接検査するケースを削除。`PlaybackCommandsTest` が実 ExoPlayer でキュー削除直後の再生継続と、完了した回を飛ばした次のキューへの遷移を確認する。 |
| `PlayerDeviceLayoutTest.darkThemeAlsoPaintsTheCollapsedControls` | 暗色の描画を、同じ高密度画面でロード前後と開閉後を確認する `loadingThenRestoringPlayerAndClosingItDoesNotLeaveAWhitePanel` に統合。明色の初期フレームにも実描画の検査を置く。 |
| `PlayerInteractionTest.downwardSwipeOnArtworkReturnsToTheUnderlyingScreen` | アートワークが横スワイプと縦方向の閉じる操作を両立できるかを、`PlayerPolishTest.horizontalSwipesChangePlayerPagesAndArtworkAllowsVerticalDismissal` で連続して確認する。 |
| `PlayerPolishTest.mixedListsShowCoversWhilePodcastListsDoNot` | 画像の有無をアクセシビリティ用ラベルだけで判断するケースを削除。表紙の表示と行の構成は明暗の画面カタログで確認できる。オフラインで表紙が消える不具合には実通信の `ArtworkCacheTest` を使う。 |
| `PlayerPolishTest.completedSheetsRemainMountedUntilTheExitAnimationFinishes` | アニメーションの途中でテスト用の変数を読むケースを削除。シートを閉じられることと、元の画面が残ることは戻る操作・追加編集のテストで確認する。閉じる途中の見た目は画面レビューの対象とした。 |
| `PodcastAppTest.searchResultRequiresExplicitSubscription` | 提示文と明示の登録操作を `SearchNavigationTest.registeringFromResultsOpensDetailsOnlyAfterSuccessAndRegisteredRowsReopenThem` に移した。登録失敗・再試行・登録済み行の再表示も同じ経路で確認する。 |
| `PodcastAppTest.narrowScreenSupportsLargeText` | 検索タブの存在だけを調べるケースを、明示実行の `ScreenCapture.captureLibraryWithLargeText` に移した。文字拡大時に実際に操作できるかは、再生画面と番組の絞り込みテストで確認する。 |
| `PodcastAppTest.fullPlayerDetailsAndQueueActionsRemainAccessible` | 再生画面の詳細ページと番組への遷移は `EpisodeNavigationTest.playerDetailsCanAlsoOpenThePodcast`、キュー編集シートは `SystemBackNavigationTest.playerBackLeavesTheUnderlyingQueueSelectionIntact` で実操作する。ダウンロードアイコンの不在確認は画面レビューに委ねた。 |
| `PodcastDirectoryTest.spotifyEpisodeMetadataResolvesItsParentSeries` | 検索語を問わず同じ候補を返す応答から、番組名を検索した場合にだけ候補を返す応答へ変更。Spotifyの番組リンクとエピソードリンクを `spotifyShowAndEpisodeLinksSearchForTheSeriesTitle` で確認する。 |
| `PodcastDirectoryTest.temporaryRedirectDoesNotBecomeTheStoredSubscriptionAddress` | 取得先を注入するケースを削除。`PodcastHttpTest.largeFeedsStreamPastTheOldEightMegabyteLimit` の実リダイレクトで、登録URLを維持しつつ相対音声URLを転送先に対して解決することを確認する。 |
| `PodcastDownloadsTest.finishedDownloadUsesTheLocalAudioAndSurvivesReloading` | 取得完了からローカル再生への切り替えは `downloadCompletionEnablesOfflinePlaybackUntilTheFileDisappears`、再起動後も音声と参照を利用できることは `favoriteAudioRemainsLocalAfterCompletionAndReloading` で確認する。 |
| `PodcastDownloadsTest.missingFileFallsBackToStreamingInsteadOfClaimingOfflineAvailability` | 有効なローカル音声から、同じ取得記録のファイルが消えてリモートへ戻るまでを `downloadCompletionEnablesOfflinePlaybackUntilTheFileDisappears` で通す。 |
| `PodcastDownloadsTest.finishingPlaybackRemovesUnstarredAudioButKeepsHistory` | 聴き終わった際の音声・取得要求の削除、履歴の保存、ネットワークでの再生準備を `finishingUnstarredLocalAudioFreesStorageAndKeepsReplayAndHistory` に統合。複数キューからの取り外しは手動で再生済みにするケースと完了後のキュー遷移でも確認する。 |
| `PodcastLibraryFeaturesTest.backlogRulesSeeOldEpisodesAndTextBeyondThePreview` | 検索・キュールールが一覧の初期ページ外にある古い回と省略前の説明を見つけることを、一つのカタログで確認する。 |
| `PodcastOpmlTest.exportedUtf8SubscriptionsRoundTripWithXmlEscaping` | 日本語、XMLの特殊文字、URL、OPMLの出力形式を、DocumentProviderから読み書きする往復テストへ移した。 |
| `PodcastOpmlTest.importingAddsSubscriptionsWithoutOverwritingExistingData` | 重複インポートで購読名、回、再生位置、キュー、取得参照を上書きしないことを、DocumentProviderから同じファイルを繰り返し読み込んで確認する。 |
| `PodcastStoreTest.refreshKeepsHistoryAndOldEpisodesMissingFromTheLatestFeed` | 更新時に消えた旧回を保持することは `PodcastDownloadsTest.rotatingAudioUrlWithoutGuidUpdatesTheSavedEpisodeAndKeepsItsProgress`、更新されたタイトルと保存済み再生位置を維持することはHTTPの条件付き更新テストで確認する。 |
| `PodcastUxTest.searchQuerySurvivesSwitchingTabs` | タブをまたいで検索語が残ることを、検索結果から戻った際の入力・スクロール復元を確認する `SearchNavigationTest.browsingAndBackPreserveSearchAndNeverSubscribe` に統合した。 |
| `SystemBackNavigationTest.podcastReturnsToLibraryWithRestoredMiniPlayer` | キャンセルと確定の両方を、尺の遅延到着で戻る操作が奪われた不具合を再現する `durationArrivingAfterRestorationDoesNotMakeCollapsedPlayerConsumeBack` に統合した。 |
| `SystemBackNavigationTest.podcastReturnsWithoutAPlayer` | プレーヤーがない場合は、別タブのエピソード詳細から番組を開き、同じ一覧位置へ戻る `EpisodeNavigationTest.episodeDetailsOpenThePodcastAndBackRestoresListPosition` で確認する。 |

## 残したテストから減らした確認と負荷

| 対象 | 変更した理由と確認する不具合 |
| --- | --- |
| `AppNavigationTest`、`SystemBackNavigationTest`、共有・購読解除のUIテスト | 同じ更新間隔の再選択、同じハンドラーを使う全タブルート、同じモーダル操作の繰り返しを削った。更新の停止・再開、戻る操作の競合、ネストしたシート、購読解除の確定とキャンセルは実操作で確認する。解除ダイアログの固定座標も削った。 |
| `EpisodeFeaturesTest`、`PlaybackCommandsTest` | 末尾スキップを模擬プレーヤーから実 ExoPlayer に切り替え、完了通知時の回と保存位置を確認する。チャプターの自己往復と素の改行文字列の検査を削り、チャプターのDB読み書き・時刻解釈・RSS内の段落は各経路で確認する。 |
| `PodcastAppTest`、`PlayerInteractionTest`、`LibraryFeatureUiTest` | ミニプレーヤーのボタン中心の厳密な座標、同じ全画面30秒送り操作、既に改行済みの本文の改行検査を削った。入力からのリンク作成、拡大時の送り操作、保存中と未保存を含む絞り込みの代表ケースを残した。残り時間は本番フォーマッターから計算せず表示文を固定した。 |
| `PodcastDownloadsTest`、`MobileDataPlaybackTest` | 同型の署名URL更新・失敗回の再取得の反復、充電待ちとWi-Fi待ちで重なる回線許可の判定、警告の初期値と実通信前に止める判定の重複を削った。失敗時の手動再試行、保存完了・欠損、Wi-Fi制限・モバイル確認はそれぞれ異なる挙動を確認する。 |
| `PodcastLibraryFeaturesTest`、`PodcastStoreTest` | 保存件数の境界を超える最小のカタログに縮め、長い説明は必要な回だけに付けた。同じ倍速遷移の反復と、並行数を厳密に3に固定する検査を削った。複数購読の取得が並行しつつ上限を守ることと、片方の購読を解除した際のお気に入りの扱いを確認する。 |
| `PodcastHttpTest`、`PodcastOpmlTest`、`PodcastDirectoryTest` | 圧縮ページの文字コード検査から追加のリダイレクトを削り、実フィードの転送・相対参照の検査に委ねた。不正OPMLの再確認を省き、容量制限と公開RSSがない場合は固有のエラーまで確認する。 |
| `AudioNormalizationIntegrationTest`、`LoudnessNormalizerTest` | PCM断片と倍速の音声サンプルを短縮。サンプルレートとチャンネル数の総当たり、PCMの8bit・32bit整数の試料を削った。16bitの保存音声、バイト境界をまたぐ24bit、float、モノラル・ステレオ、倍速時の最終リミッターを確認する。8bit・32bit整数だけの変換不具合はこの回帰セットでは直接検出しない。 |
| `CaptureScreen`、`ScreenCapture`、`LibraryFeatureUiTest`、`PlayerDeviceLayoutTest`、`PodcastAppTest` | 比較用PNGの書き込みを `-PcaptureScreenshots=true` のときだけにした。通常の画面操作テストから疑似表紙画像の生成も削った。再生パネルが消える不具合の画素判定は通常実行で継続する。 |

## 確認を残した境界

- 旧版のDB、購読データ、キューを整理しても残すべき履歴を、公開時のSQL、実際のファイル、SQLiteで確認する。`PodcastMigrationTest`、`PodcastStoreTest`、`LibraryUndoTest`、`PodcastDownloadsTest`、`PlaybackQueueTest`、`PodcastOpmlTest`。
- 音声の再開・連続再生、回線の確認、音声処理は、ExoPlayer、ループバックの通信、PCM試料で確認する。`PlaybackCommandsTest`、`EpisodeFeaturesTest`、`MobileDataPlaybackTest`、`AudioNormalizationIntegrationTest`、`LoudnessNormalizerTest`。
- 購読検索、フィード更新、表紙の取得と再利用は、公開フォーマットの試料、HTTPの応答、実キャッシュで確認する。`PodcastDirectoryTest`、`FeedParserTest`、`PodcastHttpTest`、`PodcastLibraryFeaturesTest`、`ArtworkCacheTest`。
- 番組とエピソードの絞り込み、ドラッグ、再生、設定、戻る操作を、各画面の入口から確認する。`AppNavigationTest`、`EpisodeNavigationTest`、`LibraryFeatureUiTest`、`PlayerDeviceLayoutTest`、`PlayerInteractionTest`、`PlayerPolishTest`、`PodcastAppTest`、`PodcastUxTest`、`SearchNavigationTest`、`SettingsNavigationTest`、`SystemBackNavigationTest`。

## 検証結果

- JDK 21・Android SDK 36 で `testDebugUnitTest lintDebug assembleDebug` を実行し、通常テスト161件、lint、Debug APKのビルドが成功した。
- `-PcaptureScreenshots=true` の実行では166件が成功し、明暗のカタログ、拡大文字、機能別と高密度画面の画像出力を確認した。
- 通常実行のJUnit XMLに記録された時間の合計は、削除前25.4秒、最終確認21.2秒だった。各版1回のローカル計測。

実行コマンドと画面撮影の出力先は [開発・テスト](testing.md) を参照。
