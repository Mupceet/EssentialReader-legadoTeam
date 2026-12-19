package io.legado.app.eink.bridge

import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.eink.contract.BookHandle
import io.legado.app.eink.contract.ReaderBookSnapshot
import io.legado.app.eink.contract.ReaderCloudProgress
import io.legado.app.eink.contract.ReaderEngine
import io.legado.app.eink.contract.ReaderEngineCallback
import io.legado.app.eink.contract.ReaderFontOption
import io.legado.app.eink.contract.ReaderFontSelection
import io.legado.app.eink.contract.ReaderHeaderFooterVisibility
import io.legado.app.eink.contract.ReaderPageSnapshot
import io.legado.app.eink.contract.ReaderPrepareResult
import io.legado.app.eink.contract.ReaderSourceInfo
import io.legado.app.eink.contract.ReaderStyleCatalog
import io.legado.app.eink.contract.ReaderSyncTrigger
import io.legado.app.eink.contract.ReaderTextStyle
import io.legado.app.eink.contract.ReaderTipSlot
import io.legado.app.eink.contract.ReaderTipSlots
import io.legado.app.eink.contract.ReaderTipTypefaces
import io.legado.app.eink.contract.ReaderTipVisual
import io.legado.app.eink.contract.SessionShelfOpResult
import io.legado.app.eink.contract.StartCacheResult
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.addType
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isLocalModified
import io.legado.app.help.book.isOnLineTxt
import io.legado.app.help.book.isType
import io.legado.app.help.book.removeType
import io.legado.app.help.book.update
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ReadTipConfig
import io.legado.app.help.config.ReaderInfoPart
import io.legado.app.help.config.ReaderInfoTemplate
import io.legado.app.help.config.ReaderInfoValues
import io.legado.app.help.source.getSourceType
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.browser.WebViewActivity
import io.legado.app.ui.widget.BatteryView
import io.legado.app.ui.login.SourceLoginJsExtensions
import io.legado.app.utils.RealPathUtil
import io.legado.app.utils.dpToPx
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isTrue
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.spToPx
import io.legado.app.utils.startActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import splitties.init.appCtx
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min
import kotlin.math.roundToInt

/** Book 快照实现。 */
internal class ReaderBookSnapshotImpl(override val handle: BookHandle) : ReaderBookSnapshot {
    val book: Book get() = (handle as BookHandleImpl).book
    override val bookUrl: String get() = book.bookUrl
    override val name: String get() = book.name
    override val author: String get() = book.author
    override val isLocal: Boolean get() = book.isLocal
    override val isInBookshelf: Boolean get() = !book.isType(BookType.notShelf)
}

/**
 * 阅读器端口实现：ReadBook 全局状态机 + ChapterProvider 排版引擎的
 * 纯转发（含宿主单轨回调 → 模块回调的适配与样式快照映射）。
 * 排版产物经 [ReaderPageSnapshotMapper] 映射为模块快照；云端进度同步
 * 编排经 [ReaderProgressSyncer] 落地。
 *
 * 本上游差异：
 *  - ReadBook.CallBack 为单轨全量接口（业务 + 渲染方法同轨，含
 *    LayoutProgressListener 的 onLayoutException/cancelSelect）——
 *    适配器实现一个接口即可，注册/注销单轨走；
 *  - 排版写路径为 ReadBookConfig/ReadTipConfig 直写 + save() +
 *    upStyle()（本宿主无只读化护栏与 ReadStyleGateway）；
 *  - 章节缓存走 CacheBook.start(context, book, start, end)（非 suspend）；
 *  - 标题字号为「正文 + 增量」模型（引擎 titlePaint = textSize+titleSize），
 *    契约 TITLE_SIZE 绝对值在映射期换算；正文字重仅 0/1/2 预设（引擎
 *    getPaints），契约自定义字重 100..900 就近量化；
 *  - 标题/页眉无独立字体与字重（引擎单字体），相关协商参数不进目录。
 */
internal object ReaderEngineImpl : ReaderEngine {

    init {
        // 引擎视口变化的重排闭环（完整模式 ReadBookActivity 的 UP_CONFIG
        // 观察同款）：宿主 upViewSize 对纯高度变化防抖 300ms，模块侧
        // updateViewSize 后的立即重排会以旧视口分页——UP_CONFIG[5]（视口
        // 尺寸已生效）到达时重载当前章，消除切状态栏/旋转后的旧分页错位
        // （正文越界进页脚带）。仅在 E-Ink 持有阅读回调时生效，完整模式
        // 由自身观察者处理，不双发。
        com.jeremyliao.liveeventbus.LiveEventBus
            .get(EventBus.UP_CONFIG, ArrayList::class.java)
            .observeForever { values ->
                if (ReadBook.callBack !is EngineCallBackAdapter) return@observeForever
                // 仅重排场景（已有排版产物；首次装载的 UP_CONFIG[5] 不重发，
                // 对齐完整模式 isInitFinish 守卫）
                if (ReadBook.curTextChapter == null) return@observeForever
                @Suppress("UNCHECKED_CAST")
                (values as? List<Int>)?.forEach { value ->
                    if (value == 5) {
                        ReadBook.loadContent(resetPageOffset = false)
                    }
                }
            }
    }

    private fun Book.snapshot() = ReaderBookSnapshotImpl(BookHandleImpl(this))

    private fun snapshotOf(book: Book?): ReaderBookSnapshot? = book?.snapshot()

    // ---- 注册与生命周期 ----

    /** 按回调实例缓存适配器（ReadBook 注销用恒等比较，必须同一实例）。 */
    private var cachedAdapter: EngineCallBackAdapter? = null

    private fun adapterFor(callback: ReaderEngineCallback): EngineCallBackAdapter =
        cachedAdapter?.takeIf { it.callback === callback }
            ?: EngineCallBackAdapter(callback).also { cachedAdapter = it }

    override fun register(callback: ReaderEngineCallback) {
        // 云端超前确认经同步器转发到当前注册回调（同步器内部转异步）
        ReaderProgressSyncer.onCloudProgressNewer = callback::onCloudProgressNewer
        ReadBook.register(adapterFor(callback))
    }

    override fun unregister(callback: ReaderEngineCallback) {
        val adapter = adapterFor(callback)
        if (ReadBook.callBack === adapter) {
            ReaderProgressSyncer.onCloudProgressNewer = null
            ReaderProgressSyncer.resetChapterJumped()
        }
        ReadBook.unregister(adapter)
    }

    override fun isRegistered(callback: ReaderEngineCallback): Boolean {
        val current = ReadBook.callBack
        return current is EngineCallBackAdapter && current.callback === callback
    }

    override fun saveReadingProgress() {
        ReadBook.saveRead()
    }

    // ---- 云端进度同步（ReaderProgressSyncer 编排） ----

    override fun syncCloudProgress(trigger: ReaderSyncTrigger) =
        ReaderProgressSyncer.sync(trigger)

    override fun applyCloudProgress(progress: ReaderCloudProgress) =
        ReaderProgressSyncer.applyCloudProgress(progress)

    override fun coverCloudProgress() =
        ReaderProgressSyncer.coverCloudProgress()

    // ---- 会话只读状态 ----

    override val sessionBook: ReaderBookSnapshot?
        get() = snapshotOf(ReadBook.book)

    override val sessionBookUrl: String?
        get() = ReadBook.book?.bookUrl

    override val chapterSize: Int
        get() = ReadBook.chapterSize

    override val currentChapterIndex: Int
        get() = ReadBook.durChapterIndex

    override val currentPageIndex: Int
        get() = ReadBook.durPageIndex

    override val engineMessage: String?
        get() = ReadBook.msg

    override val hasLaidOutPages: Boolean
        get() = ReadBook.curTextChapter?.pages?.isNotEmpty() == true

    override val currentChapterPageSize: Int
        get() = ReadBook.curTextChapter?.pageSize ?: 0

    /**
     * 当前章最近一次正文下载尝试失败且尚未成功（宿主 downloadFailChapters
     * 信号）：「获取正文失败」类文案被引擎排版成普通页（非 error 态），
     * 模块侧凭本信号识别失败页驱动网络恢复自愈。成功下载即逐章移除
     * （ReadBook 同步维护），换书/重载整表清空，无需宿主额外复位。
     */
    override val currentChapterDownloadFailed: Boolean
        get() = ReadBook.downloadFailChapters.containsKey(ReadBook.durChapterIndex)

    override fun currentPage(): ReaderPageSnapshot? {
        val chapter = ReadBook.curTextChapter ?: return null
        return chapter.getPage(ReadBook.durPageIndex)?.let(ReaderPageSnapshotMapper::map)
    }

    // ---- 会话控制 ----

    override fun loadBook(book: BookHandle) {
        ReadBook.upData((book as BookHandleImpl).book)
    }

    override fun reloadBook(book: BookHandle) {
        ReadBook.resetData((book as BookHandleImpl).book)
    }

    override fun setInBookshelf(value: Boolean) {
        ReadBook.inBookshelf = value
    }

    override fun clearEngineMessage() {
        ReadBook.upMsg(null)
    }

    override fun loadContent(resetPageOffset: Boolean) {
        ReadBook.loadContent(resetPageOffset = resetPageOffset)
    }

    override fun loadContent(chapterIndex: Int, resetPageOffset: Boolean) {
        ReadBook.loadContent(chapterIndex, resetPageOffset = resetPageOffset)
    }

    override fun refreshToc() {
        ReadBook.upToc()
    }

    override suspend fun resolveBook(bookUrl: String): ReaderBookSnapshot? {
        val book = appDb.bookDao.getBook(bookUrl)
            ?: appDb.searchBookDao.getSearchBook(bookUrl)?.toBook()?.apply {
                addType(BookType.notShelf)
                save()
            }
        return snapshotOf(book)
    }

    override suspend fun prepareBookData(bookHandle: BookHandle): ReaderPrepareResult {
        val book = (bookHandle as BookHandleImpl).book
        if (!book.isLocal && book.tocUrl.isEmpty()) {
            val source = ReadBook.bookSource
                ?: return ReaderPrepareResult.NoSource
            try {
                WebBook.getBookInfoAwait(source, book, canReName = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return ReaderPrepareResult.BookInfoFailure(e)
            }
        }
        if (ReadBook.chapterSize == 0 || book.isLocalModified()) {
            return loadChapterListIntoDb(book)
        }
        return ReaderPrepareResult.Success
    }

    /** 目录入库（本地书走 LocalBook；网络书重定向时替换记录并迁移缓存）。 */
    private suspend fun loadChapterListIntoDb(book: Book): ReaderPrepareResult {
        if (book.isLocal) {
            return try {
                LocalBook.getChapterList(book).let { chapters ->
                    appDb.bookChapterDao.delByBook(book.bookUrl)
                    appDb.bookChapterDao.insert(*chapters.toTypedArray())
                    appDb.bookDao.update(book)
                    ReadBook.onChapterListUpdated(book)
                }
                ReaderPrepareResult.Success
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ReaderPrepareResult.TocFailure(e)
            }
        }
        val source = ReadBook.bookSource
            ?: return ReaderPrepareResult.NoSource
        val oldBook = book.copy()
        val chapters = try {
            WebBook.getChapterListAwait(source, book, true).getOrThrow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ReaderPrepareResult.TocFailure(e)
        }
        if (oldBook.bookUrl == book.bookUrl) {
            appDb.bookDao.update(book)
        } else {
            // 目录地址重定向，替换书架记录并迁移缓存目录
            appDb.bookDao.replace(oldBook, book)
            BookHelp.updateCacheFolder(oldBook, book)
        }
        appDb.bookChapterDao.delByBook(oldBook.bookUrl)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        ReadBook.onChapterListUpdated(book)
        return ReaderPrepareResult.Success
    }

    // ---- 翻页 ----

    override fun nextPage(): Boolean =
        ReadBook.moveToNextPage() || ReadBook.moveToNextChapter(upContent = true)

    override fun prevPage(): Boolean =
        ReadBook.moveToPrevPage() || ReadBook.moveToPrevChapter(upContent = true, toLast = true)

    override fun skipToPage(pageIndex: Int) {
        ReadBook.skipToPage(pageIndex)
    }

    override fun nextChapter(): Boolean =
        ReadBook.moveToNextChapter(upContent = true)

    override fun prevChapter(): Boolean =
        ReadBook.moveToPrevChapter(upContent = true, toLast = false)

    override fun jumpToPosition(chapterIndex: Int, chapterPos: Int): Boolean {
        if (ReadBook.book == null || ReadBook.chapterSize <= 0) return false
        // 目录跳章标记：抑制随后 BookEntered 的进书同步（宿主 chapterChanged 同位）
        ReaderProgressSyncer.markChapterJumped()
        ReadBook.openChapter(
            chapterIndex.coerceIn(0, ReadBook.chapterSize - 1),
            durChapterPos = chapterPos,
        )
        return true
    }

    override val autoReadIntervalSec: Int
        get() = ReadBookConfig.autoReadSpeed

    override suspend fun setAutoReadIntervalSec(value: Int) {
        ReadBookConfig.autoReadSpeed = value
        appCtx.putPrefInt(PreferKey.autoReadSpeed, value)
    }

    // ---- 章节操作 ----

    override suspend fun refreshCurrentChapter() {
        val book = ReadBook.book ?: return
        appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)?.let { chapter ->
            BookHelp.delContent(book, chapter)
        }
        ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
    }

    override fun startCache(count: Int, cacheAll: Boolean): StartCacheResult {
        val book = ReadBook.book ?: return StartCacheResult.NothingToCache
        if (book.isLocal) return StartCacheResult.LocalBook
        val end = if (cacheAll) {
            book.totalChapterNum - 1
        } else {
            min(ReadBook.durChapterIndex + count, book.totalChapterNum - 1)
        }
        CacheBook.start(appCtx, book, ReadBook.durChapterIndex, end)
        return StartCacheResult.Started
    }

    override suspend fun addSessionBookToShelf(): SessionShelfOpResult {
        val book = ReadBook.book ?: return SessionShelfOpResult.NotApplicable
        return try {
            if (book.isType(BookType.notShelf)) {
                book.removeType(BookType.notShelf)
                if (book.order == 0) {
                    book.order = appDb.bookDao.minOrder - 1
                }
                ReadBook.inBookshelf = true
                book.save()
                SessionShelfOpResult.Success
            } else {
                SessionShelfOpResult.NotApplicable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            SessionShelfOpResult.Failure(e)
        }
    }

    override suspend fun removeSessionBookFromShelf(): SessionShelfOpResult {
        val book = ReadBook.book ?: return SessionShelfOpResult.NotApplicable
        return try {
            if (!book.isType(BookType.notShelf)) {
                book.addType(BookType.notShelf)
                ReadBook.inBookshelf = false
                book.save()
                SessionShelfOpResult.Success
            } else {
                SessionShelfOpResult.NotApplicable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            SessionShelfOpResult.Failure(e)
        }
    }

    // ---- 排版 ----

    /**
     * E-Ink 画布输入（全屏窗口尺寸 + 系统栏避让内容边距）。引擎视口取
     * 「内容区」：窗口扣除避让边距与页眉/页脚带预留——与完整模式
     * ContentTextView 尺寸（窗口扣除占位 View/带后的内容区）同构，两套
     * 阅读界面的引擎视口数值一致，共享章节缓存跨界面有效，切换不跳。
     */
    private var viewportWidth = 0
    private var viewportHeight = 0

    /** 最近一次解析的内容边距（映射期窗口坐标换算输入，[ReaderPageSnapshotMapper] 消费）。 */
    internal var contentPadding = ReaderEngine.ReaderContentPadding()

    /**
     * 排版内容边距解析：与完整模式 PageView 占位 View 同一策略同一配置
     * （vwStatusBar `isGone = hideStatusBar || 多窗`、vwNavigationBar
     * `isGone = hideNavigationBar`、vwRoot 刘海避让随
     * paddingDisplayCutouts 且顶部只在状态栏占位消失时避让）——模块只交
     * 忽略可见性的 insets 采样，策略单一事实源在宿主。
     */
    override fun resolveContentPadding(
        insets: ReaderEngine.ReaderSystemBarInsets,
        hideStatusBar: Boolean,
    ): ReaderEngine.ReaderContentPadding {
        val statusPlaceholderGone =
            hideStatusBar || inMultiWindow()
        val cutout = if (AppConfig.paddingDisplayCutouts) {
            insets
        } else {
            ReaderEngine.ReaderSystemBarInsets()
        }
        return ReaderEngine.ReaderContentPadding(
            left = cutout.cutoutLeftPx,
            top = (if (statusPlaceholderGone) 0 else insets.statusBarTopPx) +
                (if (statusPlaceholderGone) cutout.cutoutTopPx else 0),
            right = cutout.cutoutRightPx,
            bottom = (if (ReadBookConfig.hideNavigationBar) 0 else insets.navigationBarBottomPx) +
                cutout.cutoutBottomPx,
        )
    }

    private fun inMultiWindow(): Boolean {
        val activity = EInkBridge.hostActivity() ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && activity.isInMultiWindowMode
    }

    /** 全屏画布输入 → 引擎视口（内容区尺寸）：扣除避让边距与页眉/页脚带预留。 */
    private fun applyViewport() {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        ChapterProvider.upViewSize(
            viewportWidth - contentPadding.left - contentPadding.right,
            viewportHeight - contentPadding.top - contentPadding.bottom -
                headerDecorationExtentPx.roundToInt() -
                footerDecorationExtentPx.roundToInt(),
        )
    }

    override fun updateViewSize(
        width: Int,
        height: Int,
        contentPadding: ReaderEngine.ReaderContentPadding,
    ) {
        this.viewportWidth = width
        this.viewportHeight = height
        this.contentPadding = contentPadding
        applyViewport()
    }

    /**
     * 排版视口跨会话保留（ChapterProvider 为进程级单例，静态尺寸在
     * 阅读页重进时不重置），阅读页可跳过首帧尺寸等待。
     */
    override val isViewportReady: Boolean
        get() = ChapterProvider.viewWidth > 0

    override fun applyStyle(style: ReaderTextStyle) {
        ReadBookConfig.textSize = style.textSize
        ReadBookConfig.letterSpacing = style.letterSpacing
        ReadBookConfig.paragraphIndent =
            if (style.indentChars <= 0) "" else ChapterProvider.indentChar.repeat(style.indentChars)
        ReadBookConfig.lineSpacingExtra = style.lineSpacing
        ReadBookConfig.paragraphSpacing = style.paragraphSpacing
        ReadBookConfig.paddingLeft = style.paddingLeft
        ReadBookConfig.paddingTop = style.paddingTop
        ReadBookConfig.paddingRight = style.paddingRight
        ReadBookConfig.paddingBottom = style.paddingBottom
        ReadBookConfig.durConfig.headerPaddingLeft = style.headerPaddingLeft
        ReadBookConfig.durConfig.headerPaddingTop = style.headerPaddingTop
        ReadBookConfig.durConfig.headerPaddingRight = style.headerPaddingRight
        ReadBookConfig.durConfig.headerPaddingBottom = style.headerPaddingBottom
        ReadBookConfig.durConfig.footerPaddingLeft = style.footerPaddingLeft
        ReadBookConfig.durConfig.footerPaddingTop = style.footerPaddingTop
        ReadBookConfig.durConfig.footerPaddingRight = style.footerPaddingRight
        ReadBookConfig.durConfig.footerPaddingBottom = style.footerPaddingBottom
        // ---- 协商扩展参数：null = 不跨桥写（保持宿主值） ----
        style.bodyFont?.let(::applyBodyFont)
        style.bodyWeight?.let { ReadBookConfig.textBold = quantizeWeight(it) }
        // 标题字重：本宿主引擎有独立 titleBold 键（-1 跟随正文 / 0 常规 /
        // 1 粗 / 2 细，getPaints 独立消费）——预设档直传；写入即脱离
        // 「跟随正文」态（-1 仅完整模式语义可达，此后标题字重独立生效）
        style.titleWeight?.let { ReadBookConfig.titleBold = quantizeWeight(it) }
        style.titleMode?.let { ReadBookConfig.titleMode = it }
        // 引擎标题字号 = textSize + titleSize（增量模型）：契约绝对值换算
        style.titleSize?.let { ReadBookConfig.titleSize = it - style.textSize }
        style.titleTopSpacing?.let { ReadBookConfig.titleTopSpacing = it }
        style.titleBottomSpacing?.let { ReadBookConfig.titleBottomSpacing = it }
        style.headerMode?.let { ReadTipConfig.headerMode = it }
        style.footerVisible?.let { ReadTipConfig.footerMode = if (it) 0 else 1 }
        // 分隔线（0.8.2 起目录协商）：写宿主共享键，带高按配置伸缩，
        // syncTipExtents 重报视口闭环生效；模块按快照样式同值画线
        style.headerDivider?.let { ReadBookConfig.showHeaderLine = it }
        style.footerDivider?.let { ReadBookConfig.showFooterLine = it }
        // 页眉/页脚字号：宿主单键 ReadTipConfig.tipTextSize（页眉页脚同
        // 字号）；模块统一写两侧同值，header/footer 任一在场即写（防御
        // 只写单侧的调用方），setter 内按宿主值域钳制
        style.headerSize?.let { ReadTipConfig.tipTextSize = it }
            ?: style.footerSize?.let { ReadTipConfig.tipTextSize = it }
        ReadBookConfig.save()
        // tip 字号/内边距可能刚被写入：带高随之伸缩，视口重报经重排闭环
        // 生效（upStyle 内部自带 upLayout 刷新配置边距）
        syncTipExtents()
        ChapterProvider.upStyle()
    }

    /**
     * 契约自定义字重 100..900 → 引擎三预设（getPaints 的 textBold 域）：
     * 按与 {300 细, 400 常规, 900 粗} 的最近邻量化（边界 350/650）。
     */
    private fun quantizeWeight(value: Int): Int = when (value) {
        0, 1, 2 -> value
        else -> when {
            value >= 650 -> 1
            value <= 350 -> 2
            else -> 0
        }
    }

    override fun styleCatalog(): ReaderStyleCatalog = HostStyleCatalog.create()

    override suspend fun availableFonts(): List<ReaderFontOption> =
        ReaderFontFolder.listFonts()

    override suspend fun setFontFolder(uri: String) {
        ReaderFontFolder.setFolder(uri)
    }

    override fun currentStyle(): ReaderTextStyle = ReadBookConfig.snapshotStyle()

    override fun relayout() {
        ReadBook.clearTextChapter()
        val index = ReadBook.durChapterIndex
        ReadBook.removeLoading(index - 1)
        ReadBook.removeLoading(index)
        ReadBook.removeLoading(index + 1)
        ReadBook.loadContent(resetPageOffset = false)
    }

    /**
     * 装饰级轻推送（不重排）：重映射当前页经 onContentUpdated 推送新快照
     * ——模块随 pageVersion 重绘收选区预览，与 [relayout] 的推送同通道。
     *
     * 契约「标记落库后触发当前章重排」的意图是新快照携带装饰推送；本宿主
     * 划线/想法/页书签为纯覆盖装饰（快照装饰取自映射期书签表查询），不参与
     * 分页几何——全量 relayout 的「清章 → 异步重分页 → 整页换新」窗口在
     * 纯净模式（E-Ink）表现为整页跳动（实测）。MD3 宿主装饰参与分页须真
     * 重排，本宿主轻推送满足同一契约意图。回调线程不限定（模块自行切主
     * 线程）；落库先行于推送（MarksEngine 的 suspend 落库完成后调用）。
     */
    internal fun notifyPageDecorationsChanged() {
        val adapter = ReadBook.callBack as? EngineCallBackAdapter ?: return
        adapter.callback.onContentUpdated(relativePosition = 0, resetPageOffset = false, success = null)
    }

    // ---- 图片动作 ----

    /** 图片点击分派防抖（毫秒窗口，对齐宿主完整模式 ReadBookActivity 图点连击间隔）。 */
    private var lastImageActionAt = 0L

    /**
     * 图片点击动作分派（[ReaderEngine.dispatchImageAction] 实现）：复刻
     * 宿主完整模式 `ReadBookActivity.clickImg` 的执行链——书源 JS 上下文
     * 里求值图片选项的 `click` 脚本，注入 java（SourceLoginJsExtensions）/
     * book / chapter / result 绑定；脚本通常调 `java.showBrowser` 弹
     * WebView 弹层（段评半屏评论页）。
     *
     * 「点击图片方式」设置语义（AppConfig.clickImgWay）：禁用（3）不分派；
     * 仅在线书（2）对本地书不分派；其余按单次点击分派——图片查看器（1）
     * 与双击触发（4）在 E-Ink 无对应交互（模块无图片查看器、无图点双击
     * 手势），降级为单次点击分派脚本，弹层内容不因此变化。
     */
    override fun dispatchImageAction(action: String, source: String) {
        val now = System.currentTimeMillis()
        if (now - lastImageActionAt < 300L) return
        when (AppConfig.clickImgWay) {
            "3" -> return
            "2" -> if (ReadBook.book?.isOnLineTxt != true) return
            else -> Unit
        }
        val activity = EInkBridge.hostActivity() ?: return
        lastImageActionAt = now
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bookSource = ReadBook.bookSource ?: return@launch
                val java = SourceLoginJsExtensions(activity, bookSource, BookType.text)
                val book = ReadBook.book ?: return@launch
                val chapter = appDb.bookChapterDao.getChapter(
                    book.bookUrl,
                    ReadBook.durChapterIndex
                ) ?: throw NoStackTraceException("no find chapter")
                runScriptWithContext {
                    bookSource.evalJS(action) {
                        put("java", java)
                        put("book", book)
                        put("chapter", chapter)
                        put("result", source)
                    }
                }
            } catch (e: Throwable) {
                AppLog.put("执行图片链接click键值出错\n${e.localizedMessage}", e, true)
            }
        }
    }

    // ---- 会话书源信息 ----

    /**
     * 当前会话书源能力信息（[ReaderEngine.sessionSourceInfo] 实现）：
     * 从 ReadBook 会话即时读取；本地书/无会话/无书源返回 null（模块
     * 信息行随之不渲染书源段，诚实降级）。
     */
    override fun sessionSourceInfo(): ReaderSourceInfo? {
        val book = ReadBook.book ?: return null
        if (book.isLocal) return null
        val source = ReadBook.bookSource ?: return null
        return ReaderSourceInfo(
            url = source.bookSourceUrl,
            name = source.bookSourceName,
            hasLogin = !source.loginUrl.isNullOrBlank(),
            hasPayAction = !source.getContentRule().payAction.isNullOrBlank(),
        )
    }

    // ---- 章节付费 ----

    /**
     * 当前会话书源是否配置了章节付费动作（正文规则 payAction）。阅读
     * 菜单「购买本章」入口按本值渲染；本地书/无书源恒 false。
     */
    override fun hasPayAction(): Boolean {
        val book = ReadBook.book ?: return false
        if (book.isLocal) return false
        val source = ReadBook.bookSource ?: return false
        return !source.getContentRule().payAction.isNullOrBlank()
    }

    /**
     * 执行当前章付费动作（[ReaderEngine.requestChapterPay] 实现）：语义
     * 复刻宿主完整模式 ReadBookActivity.payAction 的执行链——书源 JS
     * 上下文里求值 payAction（SourceLoginJsExtensions 绑定 java/book/
     * chapter/title/baseUrl）：
     *  - 返回 URL：经宿主完整模式同款 [WebViewActivity] 打开付费页
     *    （全屏，Cookie 随 sourceOrigin 绑定书源）；用户完成购买返回后
     *    自行刷新本章见新内容；
     *  - 返回 true：清当前章缓存 → 重拉目录替换入库（ReadBookViewModel
     *    .loadChapterListAwait 同链）→ [ReadBook.onChapterListUpdated]
     *    内部 loadContent(true) 重载当前章，内容经既有回调推送模块。
     */
    override suspend fun requestChapterPay(): ReaderEngine.ReaderPayResult {
        val book = ReadBook.book
            ?: return ReaderEngine.ReaderPayResult.Failed(
                NoStackTraceException("无阅读会话")
            )
        if (book.isLocal) {
            return ReaderEngine.ReaderPayResult.Failed(
                NoStackTraceException("本地书籍无付费动作")
            )
        }
        val source = ReadBook.bookSource
            ?: return ReaderEngine.ReaderPayResult.Failed(
                NoStackTraceException("no book source")
            )
        val payAction = source.getContentRule().payAction
        if (payAction.isNullOrBlank()) {
            return ReaderEngine.ReaderPayResult.Failed(
                NoStackTraceException("no pay action")
            )
        }
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
            ?: return ReaderEngine.ReaderPayResult.Failed(
                NoStackTraceException("no find chapter")
            )
        return try {
            // JS 求值在调用方协程上下文（runScriptWithContext 随挂起让出）；
            // java 绑定的宿主弹层（showBrowser 等）以 E-Ink 宿主 Activity
            // 为事务宿主，同 dispatchImageAction 口径
            val activity = EInkBridge.hostActivity()
            val java = activity?.let { SourceLoginJsExtensions(it, source, BookType.text) }
            val result = runScriptWithContext {
                source.evalJS(payAction) {
                    put("java", java)
                    put("book", book)
                    put("chapter", chapter)
                    put("title", chapter.title)
                    put("baseUrl", chapter.url)
                    put("result", null)
                    put("src", null)
                }.toString()
            }
            when {
                result.isAbsUrl() -> {
                    val host = EInkBridge.hostActivity()
                        ?: return ReaderEngine.ReaderPayResult.Failed(
                            NoStackTraceException("宿主界面不在前台")
                        )
                    withContext(Dispatchers.Main) {
                        host.startActivity<WebViewActivity> {
                            putExtra("title", host.getString(io.legado.app.R.string.chapter_pay))
                            putExtra("url", result)
                            putExtra("sourceOrigin", source.bookSourceUrl)
                            putExtra("sourceName", source.bookSourceName)
                            putExtra("sourceType", source.getSourceType())
                        }
                    }
                    ReaderEngine.ReaderPayResult.PayPageOpened
                }

                result.isTrue() -> {
                    ReadBook.curTextChapter = null
                    BookHelp.delContent(book, chapter)
                    val chapters = WebBook.getChapterListAwait(source, book, true).getOrThrow()
                    book.update()
                    appDb.bookChapterDao.delByBook(book.bookUrl)
                    appDb.bookChapterDao.insert(*chapters.toTypedArray())
                    ReadBook.onChapterListUpdated(book)
                    ReaderEngine.ReaderPayResult.ChapterRefreshed
                }

                else -> ReaderEngine.ReaderPayResult.Failed(
                    NoStackTraceException("pay action returned $result")
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            ReaderEngine.ReaderPayResult.Failed(e)
        }
    }

    // ---- 触控与页眉页脚 ----

    override val pageTouchSlop: Int
        get() = AppConfig.pageTouchSlop

    override fun headerFooterVisibility(): ReaderHeaderFooterVisibility =
        tipVisibility().also { syncTipExtents() }

    /**
     * 页眉/页脚六槽最终渲染槽位（完整模式 PageView 同源解析，契约 0.8.5 起
     * 视觉跨桥）：槽位配置（自定义模板优先、遗留档位经
     * ReaderInfoTemplate.fromLegacy 折算）逐槽经 [renderTipSlot] 解析为
     * [ReaderTipSlot]——电量图形槽保持视觉类型（不再文本化降级），模块按
     * 同形态绘制。可见性不在本口径内（headerFooterVisibility 另行协商），
     * 模块按其门控绘制。
     *
     * 模块分钟级时钟高频调用：纯查询、不抛异常（读不到页面/电量给默认值），
     * 数值口径同 PageView.setProgress/upTime/upBattery（未完成章总页数带
     * `~` 前缀、电量缺数据给 100）。
     */
    override fun headerFooterTipSlots(): ReaderTipSlots {
        val values = currentReaderInfoValues()
        fun slot(template: String?, legacyTip: Int) =
            renderTipSlot(ReadTipConfig.effectiveTemplate(template, legacyTip), values)
        return ReaderTipSlots(
            headerLeft = slot(ReadTipConfig.tipHeaderLeftTemplate, ReadTipConfig.tipHeaderLeft),
            headerMiddle = slot(ReadTipConfig.tipHeaderMiddleTemplate, ReadTipConfig.tipHeaderMiddle),
            headerRight = slot(ReadTipConfig.tipHeaderRightTemplate, ReadTipConfig.tipHeaderRight),
            footerLeft = slot(ReadTipConfig.tipFooterLeftTemplate, ReadTipConfig.tipFooterLeft),
            footerMiddle = slot(ReadTipConfig.tipFooterMiddleTemplate, ReadTipConfig.tipFooterMiddle),
            footerRight = slot(ReadTipConfig.tipFooterRightTemplate, ReadTipConfig.tipFooterRight),
        )
    }

    /** 页脚栏上下文数值（PageView.setProgress/upTime/upBattery 三处合成同构）。 */
    private fun currentReaderInfoValues(): ReaderInfoValues {
        val batteryIntent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val battery = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val book = ReadBook.book
        val chapter = ReadBook.curTextChapter
        val page = chapter?.getPage(ReadBook.durPageIndex)
        val totalPages = when {
            chapter == null -> "0"
            chapter.isCompleted -> chapter.pageSize.toString()
            chapter.pageSize <= 0 -> "-"
            else -> "~${chapter.pageSize}"
        }
        return ReaderInfoValues(
            bookName = book?.name.orEmpty(),
            chapterTitle = page?.title.orEmpty(),
            time = AppConst.timeFormat.format(Date()),
            battery = battery,
            page = (ReadBook.durPageIndex + 1).toString(),
            totalPages = totalPages,
            readProgress = page?.readProgress.orEmpty(),
            chapter = (ReadBook.durChapterIndex + 1).toString(),
            totalChapters = ReadBook.chapterSize.toString(),
        )
    }

    /** 页眉/页脚可见性（宿主 PageView.upTipStyle 同构：默认档页眉随「隐藏状态栏」接管/让位）。 */
    private fun tipVisibility() = ReaderHeaderFooterVisibility(
        headerVisible = when (ReadTipConfig.headerMode) {
            1 -> true
            2 -> false
            else -> ReadBookConfig.hideStatusBar
        },
        footerVisible = ReadTipConfig.footerMode != 1,
    )

    /**
     * tip 带几何变化后的视口重报（带高 = 带预留，随可见性/字号/内边距/
     * 分隔线配置伸缩，经 extent 工厂实时计算无引擎侧状态）：变化经
     * upViewSize 的视口重排闭环生效（notifyViewSizeChange → UP_CONFIG[5]）。
     * 同步点：headerFooterVisibility（VM init/翻页/开关切换）、applyStyle
     * （字号/tip 内边距写入后）、EInkBridge.install。幂等（视口未知时
     * 安全跳过，后续 updateViewSize 会带上新带高重算）。
     */
    internal fun syncTipExtents() {
        applyViewport()
    }

    /**
     * 页眉/页脚装饰预留高度（px，排版坐标系）：**宿主完整模式 tip 带的实际
     * 布局结果**——配置内边距（llHeader/llFooter 的 setPadding）+ tip View
     * 实测高度（与完整模式同款 [BatteryView]：4/3/6/3dp 自带内边距、
     * API33+ fallbackLineSpacing 关闭、单行、引擎字体 + tipTextSize，
     * upTipStyle 同参数真实 measure）+ 分隔线（完整模式 0.5dp
     * vw_top/vw_bottom_divider，按 showHeaderLine/showFooterLine 配置计入
     * 布局，像素取整同 XML 解析口径）。带高与完整模式逐像素一致，引擎视口
     * （applyViewport 扣减）两界面数值一致，切换不跳。带隐藏时为 0。
     *
     * 布局尊重配置、绘制尊重模式：分隔线空间恒为带的一部分（配置开），
     * E-Ink 不绘制（快照样式 headerDivider/footerDivider 恒 false，模块
     * 按 true 才画）——分隔线位留在带内（页眉带底/页脚带顶），文本锚点
     * （顶锚/底锚）不受影响。
     */
    override val headerDecorationExtentPx: Float
        get() = if (tipVisibility().headerVisible) {
            tipBandExtentPx(
                ReadBookConfig.durConfig.headerPaddingTop,
                ReadBookConfig.durConfig.headerPaddingBottom,
                ReadBookConfig.showHeaderLine,
            ).toFloat()
        } else 0f

    override val footerDecorationExtentPx: Float
        get() = if (tipVisibility().footerVisible) {
            tipBandExtentPx(
                ReadBookConfig.durConfig.footerPaddingTop,
                ReadBookConfig.durConfig.footerPaddingBottom,
                ReadBookConfig.showFooterLine,
            ).toFloat()
        } else 0f

    /** 分隔线厚度（dp，完整模式 vw_top/vw_bottom_divider 同值）。 */
    private const val TIP_DIVIDER_DP = 0.5f

    /**
     * tip 带高（px）= 宿主配置内边距 + tip View 实测高 + 分隔线（按配置）。
     * 分隔线像素取整同 XML layout_height 的 complexToDimensionPixelSize 口径。
     */
    private fun tipBandExtentPx(paddingTopDp: Int, paddingBottomDp: Int, dividerVisible: Boolean): Int =
        paddingTopDp.dpToPx() + measuredTipRowPx() + paddingBottomDp.dpToPx() +
            (if (dividerVisible) tipDividerPx() else 0)

    private fun tipDividerPx(): Int =
        (TIP_DIVIDER_DP * appCtx.resources.displayMetrics.density + 0.5f).toInt()

    /** 同参数实测缓存（字体实例/字号/密度任一变化即失效；extent 端口与视口重报双线程读）。 */
    private var measuredTipRowCache: Pair<Triple<Typeface?, Int, Float>, Int>? = null

    /**
     * tip View 实测高度（px，含 [BatteryView] 构造器自带内边距）：与完整
     * 模式 upTipStyle 同参数（isBattery=false → 引擎字体、tipTextSize、
     * 单行 + 省略号，XML 同款），真实 measure 保证与 View 层带同像素。
     */
    @Synchronized
    private fun measuredTipRowPx(): Int {
        val typeface = ChapterProvider.typeface
        val sizeSp = ReadTipConfig.tipTextSize
        val density = appCtx.resources.displayMetrics.density
        measuredTipRowCache?.takeIf {
            it.first.first === typeface && it.first.second == sizeSp && it.first.third == density
        }?.let { return it.second }
        val view = BatteryView(appCtx)
        view.isBattery = false
        view.typeface = typeface ?: Typeface.DEFAULT
        view.textSize = sizeSp.toFloat()
        view.setSingleLine(true)
        view.ellipsize = android.text.TextUtils.TruncateAt.END
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
        )
        val px = view.measuredHeight
        measuredTipRowCache = Triple(typeface, sizeSp, density) to px
        return px
    }

    /**
     * 页眉/页脚有效字体与字号：本宿主无独立页眉/页脚字体键——按契约
     * 「跟随正文」链解析即引擎正文画笔当前字体（含 textFont 文件字体与
     * systemTypefaces 系统预设的解析结果）。字号按完整模式同款 sp→px 口径
     * （[spToPx]，TypedValue 走 scaledDensity，含系统字体缩放）解析出像素值
     * 随 [ReaderTipTypefaces] 跨桥，模块不再自行 sp × density；与带高实测
     * （[measuredTipRowPx] 的 view.textSize 同 sp 值）同源同缩放口径。
     */
    override fun headerFooterTypefaces(): ReaderTipTypefaces {
        val typeface: Typeface? = ChapterProvider.contentPaint.typeface
        val sizePx = ReadTipConfig.tipTextSize.toFloat().spToPx()
        return ReaderTipTypefaces(
            header = typeface,
            footer = typeface,
            headerSizePx = sizePx,
            footerSizePx = sizePx,
        )
    }

    /** 字体 path → Typeface 进程级缓存（预览列表逐项加载，同路径不重复解码）。 */
    private val fontTypefaceCache = ConcurrentHashMap<String, Typeface>()

    /**
     * 字体文件 path → Typeface（字体选择列表逐项名称/示例预览用，阅读
     * 字体与应用字体两列表共用）：加载口径与宿主引擎 ChapterProvider.
     * loadTypeface 同构（content:// 经 FileDescriptor Builder，API < 26
     * 经 RealPathUtil 实路径，其余按文件路径），外裹进程级缓存。
     */
    override suspend fun loadFontTypeface(path: String): Typeface? =
        withContext(Dispatchers.IO) {
            fontTypefaceCache[path] ?: runCatching {
                when {
                    path.isContentScheme() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                        appCtx.contentResolver.openFileDescriptor(path.toUri(), "r")!!.use {
                            Typeface.Builder(it.fileDescriptor).build()
                        }

                    path.isContentScheme() ->
                        Typeface.createFromFile(RealPathUtil.getPath(appCtx, path.toUri()))

                    else -> Typeface.createFromFile(path)
                }
            }.getOrNull()?.also { fontTypefaceCache[path] = it }
        }

    override fun formatTimeNow(): String =
        AppConst.timeFormat.format(Date()).toString()

    /**
     * 宿主单轨回调适配（每回调实例缓存一份，恒等比较安全）：
     * ReadBook.CallBack 全量接口（业务 + 渲染方法同轨）。
     */
    private class EngineCallBackAdapter(val callback: ReaderEngineCallback) : ReadBook.CallBack {

        override fun upMenuView() = callback.onRequestShowMenu()

        override fun loadChapterList(book: Book) {
            callback.onLoadChapterList(
                ReaderBookSnapshotImpl(BookHandleImpl(book))
            )
        }

        // readPositionVersion 为宿主进度恢复竞态的版本守卫：E-Ink 单会话
        // 流程由模块自身状态机驱动，不消费该版本（透传忽略）。
        // 当前章内容更新先驱动高亮规则管线（改度量规则的二次重排触发，
        // 完整模式 ContentTextView.upHighlight 的 E-Ink 同位职责）：重排
        // 完成经本回调再发一轮，映射器届时带规则样式出快照。
        override fun upContent(
            relativePosition: Int,
            resetPageOffset: Boolean,
            readPositionVersion: Long?,
            success: (() -> Unit)?,
        ) {
            if (relativePosition == 0) ReaderPageSnapshotMapper.driveHighlightRules()
            callback.onContentUpdated(relativePosition, resetPageOffset, success)
        }

        override suspend fun upContentAwait(
            relativePosition: Int,
            resetPageOffset: Boolean,
            readPositionVersion: Long?,
            success: (() -> Unit)?,
        ) {
            if (relativePosition == 0) ReaderPageSnapshotMapper.driveHighlightRules()
            callback.onContentUpdated(relativePosition, resetPageOffset, success)
        }

        override fun pageChanged() = callback.onPageChanged()

        override fun contentLoadFinish() = callback.onContentLoadFinish()

        override fun upPageAnim(upRecorder: Boolean) {}

        override fun notifyBookChanged() = callback.onNotifyBookChanged()

        override fun sureNewProgress(progress: io.legado.app.data.entities.BookProgress) {}

        override fun onLayoutException(e: Throwable) = callback.onLayoutException(e)

        override fun cancelSelect() {}
    }
}

/** 从阅读配置读取排版参数快照（含协商扩展参数读回）。 */
private fun ReadBookConfig.snapshotStyle(): ReaderTextStyle = ReaderTextStyle(
    textSize = textSize,
    letterSpacing = letterSpacing,
    indentChars = paragraphIndent.count { it == ChapterProvider.indentChar[0] },
    lineSpacing = lineSpacingExtra,
    paragraphSpacing = paragraphSpacing,
    paddingLeft = paddingLeft,
    paddingTop = paddingTop,
    paddingRight = paddingRight,
    paddingBottom = paddingBottom,
    headerPaddingLeft = durConfig.headerPaddingLeft,
    headerPaddingTop = durConfig.headerPaddingTop,
    headerPaddingRight = durConfig.headerPaddingRight,
    headerPaddingBottom = durConfig.headerPaddingBottom,
    footerPaddingLeft = durConfig.footerPaddingLeft,
    footerPaddingTop = durConfig.footerPaddingTop,
    footerPaddingRight = durConfig.footerPaddingRight,
    footerPaddingBottom = durConfig.footerPaddingBottom,
    bodyFont = currentBodyFont(),
    bodyWeight = textBold,
    // 标题字重读回：-1（跟随正文）按 getPaints 语义折算等效预设档
    //（textBold 细体档标题为常规，否则标题默认加粗），显式 0/1/2 直传
    titleWeight = when (titleBold) {
        0, 1, 2 -> titleBold
        // -1 跟随正文：textBold=2 时标题随常规、其余随粗
        else -> if (textBold == 2) 0 else 1
    },
    titleMode = titleMode,
    // 引擎增量模型读回为绝对值
    titleSize = textSize + titleSize,
    titleTopSpacing = titleTopSpacing,
    titleBottomSpacing = titleBottomSpacing,
    // 宿主 0 档（随状态栏）读回 null：不管理
    headerMode = ReadTipConfig.headerMode.takeIf { it != 0 },
    footerVisible = ReadTipConfig.footerMode != 1,
    // 页眉/页脚字号：宿主单键两侧同读（getter 已按值域钳制）
    headerSize = ReadTipConfig.tipTextSize,
    footerSize = ReadTipConfig.tipTextSize,
    // 分隔线如实回读（0.8.2 起目录协商 + 模块恢复绘制）：模块 tip 绘制
    // 按 true 画线、带高预留按同值计入厚度，与宿主 tipBandExtentPx 的
    // 配置口径同源一致
    headerDivider = showHeaderLine,
    footerDivider = showFooterLine,
)

/**
 * 正文字体：文件路径直写 textFont；系统预设清空 textFont 并写宿主
 * systemTypefaces 键（0 无衬线 / 1 衬线 / 2 等宽，与完整模式
 * FontSelectDialog 的系统字体菜单同键）。
 */
private fun applyBodyFont(selection: ReaderFontSelection) {
    when (selection) {
        is ReaderFontSelection.File -> ReadBookConfig.textFont = selection.path
        ReaderFontSelection.Sans -> {
            ReadBookConfig.textFont = ""
            AppConfig.systemTypefaces = 0
        }

        ReaderFontSelection.Serif -> {
            ReadBookConfig.textFont = ""
            AppConfig.systemTypefaces = 1
        }

        ReaderFontSelection.Mono -> {
            ReadBookConfig.textFont = ""
            AppConfig.systemTypefaces = 2
        }

        // FollowBody 仅对标题/页眉合法（本宿主无标题/页眉字体协商行）；
        // 正文收到属无意义输入，契约 0.8.0 起按 Sans 处理（模块 UI 不产生
        // 该组合，此为防御口径）
        ReaderFontSelection.FollowBody -> applyBodyFont(ReaderFontSelection.Sans)
    }
}

private fun currentBodyFont(): ReaderFontSelection {
    val path = ReadBookConfig.textFont
    if (path.isNotEmpty()) return ReaderFontSelection.File(path)
    return when (AppConfig.systemTypefaces) {
        1 -> ReaderFontSelection.Serif
        2 -> ReaderFontSelection.Mono
        else -> ReaderFontSelection.Sans
    }
}

/**
 * 单槽模板 → 契约槽位（完整模式 ReaderInfoTemplateRenderer 的契约投影，
 * 契约 0.8.5 起 ReaderTipSlots 宿主义务）：电量图形保持视觉类型不再文本化
 * 降级——
 *  - `{电量图标数值}`（框内数字）→ [ReaderTipVisual.BATTERY_INNER]，与
 *    BatteryLevelSpan(showLevel) 的框体描边+框内数值同形态；
 *  - `{电量图标}`（框内填充）→ [ReaderTipVisual.BATTERY_ICON]，与
 *    BatteryLevelSpan(showLevel=false) 的框体描边+按电量填充同形态；
 *  - 同槽还含文本部件时（如遗留「时间+电量」档折叠模板 `{时间}  {电量图标}`）
 *    投 [ReaderTipVisual.BATTERY_INNER] 随行携带文本——模块 BATTERY_ICON/
 *    BATTERY_OUTER 不绘制槽位文本，保文本只能走框内数字形态（MD3 系参考
 *    宿主 timeBattery→BATTERY_INNER 同构；完整模式的填充条在此改绘为框内
 *    数值，有意偏差，墨水屏口径数字比填充条更易读）；
 *  - 纯文本槽 → [ReaderTipVisual.TEXT]（`{电量}` 本就是 `NN%` 文本），
 *    空文本 = null（不绘制）。
 *
 * 同槽多个电量部件取首个（模块单图形槽；完整模式逐个全画，有意偏差）。
 *
 * 「同型多槽只取首个」为 MD3 系完整模式工厂的 seen 去重语义（契约 KDoc
 * 镜像其形态）；本宿主完整模式 PageView 六槽独立渲染无去重——按本宿主
 * 完整模式同款保留重复（「完整模式同款槽位规则」以本宿主为准），用户
 * 有意重复配置不被吞。
 */
internal fun renderTipSlot(template: String, values: ReaderInfoValues): ReaderTipSlot? {
    val parts = ReaderInfoTemplate.parse(template, values)
    val battery = parts.filterIsInstance<ReaderInfoPart.BatteryIcon>().firstOrNull()
    val text = parts.filterIsInstance<ReaderInfoPart.Text>()
        .joinToString(separator = "") { it.value }
    if (battery == null) {
        return ReaderTipSlot(text = text).takeIf { text.isNotEmpty() }
    }
    return ReaderTipSlot(
        text = text,
        visual = if (text.isEmpty() && !battery.showLevel) {
            ReaderTipVisual.BATTERY_ICON
        } else {
            ReaderTipVisual.BATTERY_INNER
        },
        batteryPercent = battery.level,
    )
}
