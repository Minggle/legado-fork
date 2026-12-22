package io.legado.app.ui.book.search

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.TempTestDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookListPage
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.registerTempTestDb
import io.legado.app.help.config.AppConfigAccessor
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.toast.Toaster
import io.legado.app.help.toast.Toasters
import io.legado.app.model.webBook.PluginFilterSession
import io.legado.app.model.webBook.PluginSourceDelegate
import io.legado.app.model.webBook.PluginSourceDelegates
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SearchViewModelErrorReportingTest {

    private lateinit var tempDb: TempTestDb
    private lateinit var db: AppDatabase
    private var previousConfig: AppConfigAccessor? = null
    private var previousToaster: Toaster? = null
    private val toasts = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        ensureDelegateRegistered()
        delegateHandler = { _, _, _ -> BookListPage(arrayListOf(), false) }
        previousConfig = runCatching { AppConfigProviders.get() }.getOrNull()
        previousToaster = runCatching { Toasters.get() }.getOrNull()
        toasts.clear()
        AppLog.clear()
        AppConfigProviders.register(FakeAppConfigAccessor())
        Toasters.register(
            object : Toaster {
                override fun toast(message: String) {
                    toasts.add(message)
                }

                override fun toastLong(message: String) {
                    toasts.add(message)
                }
            }
        )
        tempDb = registerTempTestDb("legado-search-err-test")
        db = tempDb.appDatabase
    }

    @After
    fun tearDown() {
        delegateHandler = { _, _, _ -> BookListPage(arrayListOf(), false) }
        AppLog.clear()
        toasts.clear()
        previousConfig?.let { AppConfigProviders.register(it) }
        val prevToaster = previousToaster
        if (prevToaster != null) {
            Toasters.register(prevToaster)
        } else {
            Toasters.reset()
        }
        tempDb.close()
    }

    @Test
    fun `多源搜索失败源静默跳过不弹Toast不刷日志且好源正常返回`() = runBlocking {
        val badCalls = AtomicInteger(0)
        val goodCalls = AtomicInteger(0)
        val bad = BookSource(
            bookSourceUrl = "${TEST_PREFIX}bad",
            bookSourceName = "坏源",
            bookSourceGroup = "err-multi",
            searchUrl = "unused",
        )
        val emptySearchUrl = BookSource(
            bookSourceUrl = "https://empty-search-url.invalid",
            bookSourceName = "空搜索源",
            bookSourceGroup = "err-multi",
            searchUrl = null,
        )
        val good = BookSource(
            bookSourceUrl = "${TEST_PREFIX}good",
            bookSourceName = "好源",
            bookSourceGroup = "err-multi",
            searchUrl = "unused",
        )
        delegateHandler = { source, _, page ->
            when (source.bookSourceUrl) {
                bad.bookSourceUrl -> {
                    badCalls.incrementAndGet()
                    throw IllegalStateException("boom-bad")
                }

                good.bookSourceUrl -> {
                    goodCalls.incrementAndGet()
                    if (page == 1) {
                        BookListPage(
                            books = arrayListOf(
                                SearchBook(
                                    bookUrl = "${good.bookSourceUrl}/book-1",
                                    origin = good.bookSourceUrl,
                                    originName = good.bookSourceName,
                                    name = "书A",
                                    author = "作者A",
                                )
                            ),
                            hasNextPage = true,
                        )
                    } else {
                        BookListPage(
                            books = arrayListOf(
                                SearchBook(
                                    bookUrl = "${good.bookSourceUrl}/book-2",
                                    origin = good.bookSourceUrl,
                                    originName = good.bookSourceName,
                                    name = "书B",
                                    author = "作者B",
                                )
                            ),
                            hasNextPage = false,
                        )
                    }
                }

                else -> BookListPage(arrayListOf(), false)
            }
        }
        db.bookSourceDao.insert(bad, emptySearchUrl, good)
        // TempTestDb 首次建库会触发 AppDatabaseDefaults.onCreate，因测试未注册默认资源会记 1 条“读取默认键盘助手失败”。
        AppLog.clear()
        val vm = SearchViewModel()
        try {
            vm.updateSearchScope("err-multi")
            vm.search("kw")
            awaitIdle(vm)

            assertEquals(1, badCalls.get())
            assertEquals(1, goodCalls.get())
            assertTrue("unexpected toasts: $toasts", toasts.isEmpty())
            assertTrue("unexpected logs: ${logMessages()}", AppLog.logs.isEmpty())
            assertTrue(vm.hasMore.value)
            val groups = withTimeout(5_000) { vm.searchGroups.first { it.isNotEmpty() } }
            assertEquals(listOf("书A"), groups.single().books.map { it.name })

            vm.scrollToBottom()
            awaitIdle(vm)

            assertEquals(1, badCalls.get())
            assertEquals(2, goodCalls.get())
            assertFalse(vm.hasMore.value)
            assertTrue("unexpected toasts: $toasts", toasts.isEmpty())
            assertTrue("unexpected logs: ${logMessages()}", AppLog.logs.isEmpty())
        } finally {
            vm.close()
        }
    }

    @Test
    fun `多源翻页阶段失败同样保持静默不弹Toast不刷日志`() = runBlocking {
        val flakyCalls = AtomicInteger(0)
        val goodCalls = AtomicInteger(0)
        val flaky = BookSource(
            bookSourceUrl = "${TEST_PREFIX}flaky",
            bookSourceName = "翻页失败源",
            bookSourceGroup = "err-page2",
            searchUrl = "unused",
        )
        val good = BookSource(
            bookSourceUrl = "${TEST_PREFIX}good-p2",
            bookSourceName = "稳定源",
            bookSourceGroup = "err-page2",
            searchUrl = "unused",
        )
        delegateHandler = { source, _, page ->
            when (source.bookSourceUrl) {
                flaky.bookSourceUrl -> {
                    flakyCalls.incrementAndGet()
                    if (page == 1) {
                        BookListPage(
                            books = arrayListOf(
                                SearchBook(
                                    bookUrl = "${flaky.bookSourceUrl}/book-1",
                                    origin = flaky.bookSourceUrl,
                                    originName = flaky.bookSourceName,
                                    name = "波动书",
                                    author = "作者1",
                                )
                            ),
                            hasNextPage = true,
                        )
                    } else {
                        throw IllegalStateException("page2-boom")
                    }
                }

                good.bookSourceUrl -> {
                    goodCalls.incrementAndGet()
                    BookListPage(
                        books = arrayListOf(
                            SearchBook(
                                bookUrl = "${good.bookSourceUrl}/book-$page",
                                origin = good.bookSourceUrl,
                                originName = good.bookSourceName,
                                name = "稳定书$page",
                                author = "作者2",
                            )
                        ),
                        hasNextPage = page == 1,
                    )
                }

                else -> BookListPage(arrayListOf(), false)
            }
        }
        db.bookSourceDao.insert(flaky, good)
        AppLog.clear()
        val vm = SearchViewModel()
        try {
            vm.updateSearchScope("err-page2")
            vm.search("kw")
            awaitIdle(vm)

            assertTrue(vm.hasMore.value)
            assertTrue("unexpected toasts: $toasts", toasts.isEmpty())
            assertTrue("unexpected logs: ${logMessages()}", AppLog.logs.isEmpty())

            vm.scrollToBottom()
            awaitIdle(vm)

            assertEquals(2, flakyCalls.get())
            assertEquals(2, goodCalls.get())
            assertFalse(vm.hasMore.value)
            assertTrue("unexpected toasts: $toasts", toasts.isEmpty())
            assertTrue("unexpected logs: ${logMessages()}", AppLog.logs.isEmpty())
        } finally {
            vm.close()
        }
    }

    @Test
    fun `单源搜索失败保留日志与Toast并携带书源上下文`() = runBlocking {
        val bad = BookSource(
            bookSourceUrl = "${TEST_PREFIX}single-bad",
            bookSourceName = "单源坏源",
            searchUrl = "unused",
        )
        delegateHandler = { _, _, _ ->
            throw IllegalStateException("single-boom")
        }
        db.bookSourceDao.insert(bad)
        AppLog.clear()
        val vm = SearchViewModel()
        try {
            vm.updateSearchScope(SearchScope(bad).toString())
            vm.search("kw")
            awaitIdle(vm)

            assertFalse(vm.hasMore.value)
            assertEquals("unexpected toasts: $toasts", 1, toasts.size)
            assertTrue(toasts.single().contains("单源坏源"))
            assertTrue(toasts.single().contains("single-boom"))
            assertEquals("unexpected logs: ${logMessages()}", 1, AppLog.logs.size)
            val logMessage = AppLog.logs.single().second
            assertTrue(logMessage.contains("单源坏源"))
            assertTrue(logMessage.contains(bad.bookSourceUrl))
            assertTrue(logMessage.contains("single-boom"))
        } finally {
            vm.close()
        }
    }

    @Test
    fun `多源搜索下显式单源重搜失败保留日志与Toast并携带书源上下文`() = runBlocking {
        val badCalls = AtomicInteger(0)
        val bad = BookSource(
            bookSourceUrl = "${TEST_PREFIX}restart-bad",
            bookSourceName = "重搜坏源",
            bookSourceGroup = "err-restart",
            searchUrl = "unused",
        )
        val good = BookSource(
            bookSourceUrl = "${TEST_PREFIX}restart-good",
            bookSourceName = "重搜好源",
            bookSourceGroup = "err-restart",
            searchUrl = "unused",
        )
        delegateHandler = { source, _, _ ->
            if (source.bookSourceUrl == bad.bookSourceUrl) {
                badCalls.incrementAndGet()
                throw IllegalStateException("restart-boom")
            }
            BookListPage(
                books = arrayListOf(
                    SearchBook(
                        bookUrl = "${good.bookSourceUrl}/book-1",
                        origin = good.bookSourceUrl,
                        originName = good.bookSourceName,
                        name = "好书",
                        author = "作者",
                    )
                ),
                hasNextPage = false,
            )
        }
        db.bookSourceDao.insert(bad, good)
        AppLog.clear()
        val vm = SearchViewModel()
        try {
            vm.updateSearchScope("err-restart")
            vm.search("kw")
            awaitIdle(vm)

            assertEquals(1, badCalls.get())
            assertTrue("unexpected toasts: $toasts", toasts.isEmpty())
            assertTrue("unexpected logs: ${logMessages()}", AppLog.logs.isEmpty())

            vm.restartSourceSearch(bad)
            withTimeout(5_000) {
                while (badCalls.get() < 2 || toasts.isEmpty() || AppLog.logs.isEmpty()) {
                    delay(20)
                }
            }

            assertEquals("unexpected toasts: $toasts", 1, toasts.size)
            assertTrue(toasts.single().contains("重搜坏源"))
            assertTrue(toasts.single().contains("restart-boom"))
            assertEquals("unexpected logs: ${logMessages()}", 1, AppLog.logs.size)
            val logMessage = AppLog.logs.single().second
            assertTrue(logMessage.contains("重搜坏源"))
            assertTrue(logMessage.contains(bad.bookSourceUrl))
            assertTrue(logMessage.contains("restart-boom"))
        } finally {
            vm.close()
        }
    }

    private fun logMessages(): List<String> = AppLog.logs.map { it.second }

    private suspend fun awaitIdle(vm: SearchViewModel) {
        withTimeout(5_000) {
            while (vm.isSearching.value) {
                delay(20)
            }
        }
    }

    private class FakeAppConfigAccessor : AppConfigAccessor {
        override val threadCount: Int = 4
        override val tocCountWords: Boolean = false
        override fun setTocCountWords(value: Boolean) = Unit
        override val tocUiUseReplace: Boolean = false
        override fun setTocUiUseReplace(value: Boolean) = Unit
        override var chineseConverterType: Int = 0
        override val replaceEnableDefault: Boolean = false
        override val enableReadRecord: Boolean = false
        override val bookshelfSort: Int = 0
        override val bookshelfLayout: Int = 0
        override val bookshelfCoverHeight: Int = 120
        override val bookshelfGridWidth: Int = 120
        override val showUnread: Boolean = true
        override val bookshelfListShowKind: Boolean = false
        override val bookshelfListShowIntro: Boolean = false
        override val bookshelfListIntroLines: Int = 2
        override val bookshelfShowGroupCount: Boolean = true
        override val bookshelfFixedWidthMode: Boolean = false
        override val showLastUpdateTime: Boolean = false
        override val saveTabPosition: Int = 0
        override val bookExportFileName: String = ""
        override val episodeExportFileName: String = ""
        override val bookGroupStyle: Int = 0
        override val autoRefreshBook: Boolean = false
        override val preDownloadNum: Int = 0
        override var changeSourceCheckAuthor: Boolean = false
        override var changeSourceLoadInfo: Boolean = false
        override var changeSourceLoadToc: Boolean = false
        override var changeSourceLoadWordCount: Boolean = false
        override var searchScope: String = ""
        override var searchGroup: String = ""
        override val searchLayout: Int = 1
        override val precisionSearch: Boolean = false
        override fun setPrecisionSearch(value: Boolean) = Unit
        override val exportCharset: String = "UTF-8"
        override val webDavUrl: String = ""
        override val webDavAccount: String = ""
        override val webDavPassword: String = ""
        override val syncBookProgress: Boolean = false
        override val webDavDir: String = "legado"
        override val webDavDeviceName: String = ""
        override val ttsEngine: String = ""
        override val audioPlayUseWakeLock: Boolean = false
        override val showAddToShelfAlert: Boolean = false
        override fun setTtsEngine(value: String?) = Unit
        override val ttsSpeechRate: Int = 5
        override val ttsTimer: Int = 0
        override val themeMode: String = "0"
        override val isNightTheme: Boolean = false
        override val isEInkMode: Boolean = false
        override val systemNightTheme: Boolean = false
        override val useDefaultCover: Boolean = false
        override val coverDrawBookName: Boolean = true
        override val coverDrawBookAuthor: Boolean = true
        override val bottomBarHeight: Int = 50
        override val bottomBarIconSize: Int = 24
        override val bottomBarLabelMode: Int = 0
        override val showHome: Boolean = true
        override val showDiscovery: Boolean = true
        override val bottomNavItemOrder: String = ""
        override val defaultHomePage: String = "bookshelf"
        override var importKeepName: Boolean = false
        override var importKeepGroup: Boolean = false
        override var importKeepEnable: Boolean = false
        override val localBookImportSort: Int = 0
        override val remoteServerId: Long = 0L
        override val batchChangeSourceDelay: Int = 0
        override val webPort: Int = 1122
        override val sourceEditMaxLine: Int = Int.MAX_VALUE
        override val welcomeShowTime: Int = 0
        override val devFeat: Boolean = false
        override val bookInfoHorizontalLayout: Boolean = false
    }

    companion object {
        private const val TEST_PREFIX = "test-search-err://"

        @Volatile
        private var delegateRegistered = false

        @Volatile
        private var delegateHandler: (BookSource, String, Int) -> BookListPage = { _, _, _ ->
            BookListPage(arrayListOf(), false)
        }

        private val testDelegate = object : PluginSourceDelegate {
            override fun handles(bookSource: BookSource): Boolean =
                bookSource.bookSourceUrl.startsWith(TEST_PREFIX)

            override suspend fun getBookListAwait(
                bookSource: BookSource,
                key: String,
                page: Int,
                filters: PluginFilterSession?,
            ): BookListPage = delegateHandler(bookSource, key, page)

            override suspend fun getExploreAwait(
                bookSource: BookSource,
                url: String,
                page: Int,
                filters: PluginFilterSession?,
            ): BookListPage = BookListPage(arrayListOf(), false)

            override suspend fun getBookInfoAwait(
                bookSource: BookSource,
                book: Book,
                canReName: Boolean,
            ): Book = book

            override suspend fun getChapterListAwait(
                bookSource: BookSource,
                book: Book,
            ): Result<List<BookChapter>> = Result.success(emptyList())

            override suspend fun getContentAwait(
                bookSource: BookSource,
                book: Book,
                bookChapter: BookChapter,
            ): String = ""
        }

        @Synchronized
        private fun ensureDelegateRegistered() {
            if (!delegateRegistered) {
                PluginSourceDelegates.register(testDelegate)
                delegateRegistered = true
            }
        }
    }
}
