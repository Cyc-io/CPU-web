package cn.lizmt.cpuweb.schedule

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class JwxtRestoreTimingTest {
    private var now = 1_800_000_000_000L

    private fun snapshot(account: String = "acct-a", fetchedAt: Long = now): String {
        val course = JSONObject()
            .put("name", "药理学")
            .put("startSlot", 1)
            .put("endSlot", 2)
            .put("weeks", "1-16周")
            .put("weekList", JSONArray(listOf(1, 2, 3)))
        val cells = JSONArray().put(
            JSONObject().put("day", 1).put("bigSlot", 1).put("courses", JSONArray().put(course)),
        )
        return JSONObject()
            .put("version", 1)
            .put("completeSemester", true)
            .put("fetchedAt", fetchedAt)
            .put(
                "data",
                JSONObject()
                    .put("currentSemester", "2026-2027-1")
                    .put("currentWeek", "3")
                    .put(
                        "semesters",
                        JSONArray().put(
                            JSONObject().put("value", "2026-2027-1").put("label", "2026-27 · 秋").put("current", true),
                        ),
                    )
                    .put(
                        "weeks",
                        JSONArray((1..6).map { JSONObject().put("value", "$it").put("label", "第${it}周").put("current", it == 3) }),
                    )
                    .put("cells", cells),
            )
            .put("auth", JSONObject().put("authenticated", true).put("account", account))
            .toString()
    }

    @Test
    fun coldStartWithStaleArchiveOrExpiredAuthMustRestoreAcademicSession() {
        // Cold start painted from disk archive: result is visible, but session still needs restore.
        assertTrue(
            ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                force = false,
                hasVisibleResult = true,
                authorizationExpired = false,
                archivePendingRevalidation = true,
            ),
        )
        // Previous refresh hit an expired JWXT session: next load must restore before retrying.
        assertTrue(
            ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                force = false,
                hasVisibleResult = true,
                authorizationExpired = true,
                archivePendingRevalidation = false,
            ),
        )
        // Fresh in-memory cache with valid auth does not need redundant restore on tab switch.
        assertFalse(
            ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                force = false,
                hasVisibleResult = true,
                authorizationExpired = false,
                archivePendingRevalidation = false,
            ),
        )
        // Forced refresh or empty grid always restores first.
        assertTrue(
            ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                force = true,
                hasVisibleResult = true,
                authorizationExpired = false,
                archivePendingRevalidation = false,
            ),
        )
        assertTrue(
            ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                force = false,
                hasVisibleResult = false,
                authorizationExpired = false,
                archivePendingRevalidation = false,
            ),
        )
    }

    @Test
    fun restoredArchiveRevalidatesAndClearsExpiredBannerAfterRecovery() = runTest {
        val file = File.createTempFile("jwxt-restore-archive", ".json").apply { delete() }
        try {
            val archive = ScheduleArchive(file) { "session-fp" }
            archive.write(
                ScheduleArchive.Saved(
                    account = "acct-a",
                    semester = "2026-2027-1",
                    week = "3",
                    day = 1,
                    viewMode = "week",
                    snapshots = listOf(snapshot()),
                ),
            )
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && archive.read()?.account != "acct-a") {
                Thread.sleep(20)
            }

            val unauthorized = JSONObject()
                .put("version", 1)
                .put("auth", JSONObject().put("authenticated", false))
                .put("error", "请先完成教务授权。")
                .toString()
            val responses = mutableListOf(unauthorized, snapshot())
            val store = ScheduleStore(this, archive = archive, clock = { now }).apply {
                loader = { responses.removeAt(0) }
            }

            val restoredFromDisk = store.restoreArchive()
            assertTrue(restoredFromDisk)
            assertNotNull(store.result)
            // First load after cold start must restore academic session even though result != null.
            assertTrue(
                ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                    force = false,
                    hasVisibleResult = store.result != null,
                    authorizationExpired = store.authorizationExpired,
                    archivePendingRevalidation = restoredFromDisk,
                ),
            )

            store.markBridgeReady(autoLoad = false)
            store.load(false)
            advanceUntilIdle()
            assertTrue(store.authorizationExpired)
            assertEquals("请先完成教务授权。", store.errorMessage)

            // Banner is up: next load must trigger academic session restore again.
            assertTrue(
                ShellCoordinator.shouldRestoreAcademicSessionBeforeLoad(
                    force = false,
                    hasVisibleResult = store.result != null,
                    authorizationExpired = store.authorizationExpired,
                    archivePendingRevalidation = false,
                ),
            )

            store.load(false)
            advanceUntilIdle()
            assertFalse(store.authorizationExpired)
            assertEquals("", store.errorMessage)
            assertEquals(ScheduleStatus.Loaded, store.status)
        } finally {
            file.delete()
        }
    }
}
