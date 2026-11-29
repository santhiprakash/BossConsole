package ai.rever.boss.components.workspaces

import ai.rever.boss.plugin.workspace.PanelConfig
import ai.rever.boss.plugin.workspace.SplitConfig
import ai.rever.boss.plugin.workspace.TabConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Open from File of a file that carries an already-registered Space's id must clone the Space,
 * not impersonate it (#1919).
 *
 * `importWorkspace` saved under whatever id its JSON carried, and `fileNameFor` resolved a live
 * Space's id through `loadedFileNames` to THAT Space's file: the import overwrote the original's
 * data, the by-id list update replaced its picker row (the original vanished for "<name> 2"), and
 * deleting the clone deleted the shared file - the original's data. The identity rule now
 * re-mints an id that is already registered, so the clone gets its own file and the original
 * stays listed and intact - the outcome the issue accepts.
 *
 * `WorkspaceManager` cannot be driven from a plain test (its writes run on a `Dispatchers.Main`
 * scope), so, like `ImportReservedSpaceIdTest`, the pure rule is exercised either side of a real
 * [WorkspaceFileManager] on a temp directory, and a test Main drives the real manager end-to-end:
 * the bug was in the wiring between the rule and the manager's registered set, which only the
 * end-to-end runs pin. The last test pins that the import hands the set over.
 */
class ImportRegisteredSpaceIdTest {
    private val dir: File = Files.createTempDirectory("import-registered-space-id").toFile()
    private val fileManager = WorkspaceFileManager(dir.absolutePath)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private val layout =
        SplitConfig.SinglePanel(PanelConfig(id = "main", tabs = listOf(TabConfig(type = "terminal", title = "t"))))

    private fun space(
        id: String,
        name: String,
    ) = LayoutWorkspace(id = id, name = name, description = "d", layout = layout)

    private fun imported(
        id: String,
        registeredIds: Set<String>,
    ): LayoutWorkspace {
        val json = WorkspaceSerializer.serialize(space(id, "Shared layout"))
        // What importWorkspace does: deserialize, then fix the identity against the registered ids.
        return WorkspaceSerializer.deserialize(json).withImportableId(registeredIds)
    }

    @Test
    fun `an id already registered to a Space is re-minted`() {
        val space = imported("workspace-already-here", registeredIds = setOf("workspace-already-here"))

        assertNotEquals("workspace-already-here", space.id, "a live Space's id must not be imported under")
        assertEquals("Shared layout", space.name, "the layout itself is untouched - only the identity moves")
    }

    /** The control: a fix that re-minted EVERYTHING would pass the others without this. */
    @Test
    fun `an id nobody registered is kept exactly`() {
        assertEquals(
            "workspace-never-seen",
            imported("workspace-never-seen", registeredIds = setOf("workspace-already-here")).id,
        )
    }

    @Test
    fun `the existing gates still fire when a registered set is passed`() {
        val registered = setOf("workspace-already-here")

        assertNotEquals("Space_Themes", imported("Space_Themes", registered).id)
        assertTrue(imported("", registered).id.startsWith("workspace-"), "the id-less rule still applies")
    }

    /**
     * Drive the test Main until [predicate] holds, waiting real time for the manager's IO write
     * to land in between. Bounded so a wedged write fails the test instead of hanging it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.awaitMain(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!predicate()) {
            assertTrue(
                System.currentTimeMillis() < deadline,
                "the manager's Main-scope work did not land within 15 seconds",
            )
            Thread.sleep(20)
            runCurrent()
        }
    }

    /**
     * The issue's repro, driven through the real manager: a Space loaded off disk, then an import
     * of a file carrying that Space's id. The clone must get its own file; the original keeps its
     * row and its bytes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `importing a registered Space's id clones it instead of replacing it`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                // A Space on disk exactly as the load scan leaves it.
                val original = space("workspace-probe-base", "Probe Base")
                val originalName = WorkspaceFileManagerCommon.fileNameForId(original.id)
                fileManager.saveWorkspaceBlocking(original, originalName)
                val originalFile = File(dir, originalName)
                val untouched = originalFile.readBytes()
                val manager = WorkspaceManager(fileManager)
                awaitMain { manager.workspaces.value.any { it.id == original.id } }

                // "Open from File" of a file carrying that id, as the issue's repro did.
                val clone = manager.importWorkspace(WorkspaceSerializer.serialize(original))

                assertNotNull(clone, "the import still succeeds - it re-mints, it does not refuse")
                assertNotEquals(original.id, clone.id, "the clone must not take the original's identity")
                assertEquals("Probe Base 2", clone.name, "the name is still uniquified against the original's")

                awaitMain { manager.workspaces.value.any { it.id == clone.id } }
                assertTrue(
                    manager.workspaces.value.any { it.id == original.id },
                    "the original's picker row is not replaced",
                )
                assertContentEquals(untouched, originalFile.readBytes(), "the original's file is byte-identical")
                assertTrue(
                    File(dir, WorkspaceFileManagerCommon.fileNameForId(clone.id)).isFile,
                    "the clone was saved under its own new file",
                )
            } finally {
                Dispatchers.resetMain()
            }
        }

    /**
     * Registration a `registerWorkspace` caller leaves behind: the MCP create path persists the
     * file through its own file manager and puts only the ROW here, so `loadedFileNames` has no
     * entry to catch the id. The picker row alone must still keep it from being reused - a save
     * under `<id>.json` and the by-id row update would otherwise detach the provider's Space.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an id that is only a picker row is still re-minted`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val manager = WorkspaceManager(fileManager)
                // Drain the constructor's load before registering: its unconditional list replace
                // would otherwise drop the registered row if it landed after it.
                awaitMain { manager.workspaces.value.size >= PredefinedWorkspaces.allWorkspaces.size }
                manager.registerWorkspace(space("provider-space", "Provider Space"))

                val document = WorkspaceSerializer.serialize(space("provider-space", "Provider Space"))
                val clone = manager.importWorkspace(document)

                assertNotNull(clone)
                assertNotEquals("provider-space", clone.id, "a picker row alone still keeps the id from being reused")
                awaitMain { manager.workspaces.value.any { it.id == clone.id } }
                assertTrue(
                    manager.workspaces.value.any { it.id == "provider-space" },
                    "the provider's row survives",
                )
            } finally {
                Dispatchers.resetMain()
            }
        }

    /**
     * The healthy path through the same door: importing a file whose id nobody registered still
     * keeps that id and writes its own file - re-minting is for collisions, not every import.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an import whose id is free still saves under it`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val manager = WorkspaceManager(fileManager)
                awaitMain { manager.workspaces.value.size >= PredefinedWorkspaces.allWorkspaces.size }

                val document = WorkspaceSerializer.serialize(space("workspace-free-id", "Fresh Space"))
                val imported = manager.importWorkspace(document)

                assertNotNull(imported)
                assertEquals("workspace-free-id", imported.id, "an unregistered id is kept exactly")
                assertEquals("Fresh Space", imported.name, "and the name needs no numbering")
                awaitMain { File(dir, WorkspaceFileManagerCommon.fileNameForId(imported.id)).isFile }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** The rule is only wired if the import HANDS the registered set over. */
    @Test
    fun `importWorkspace passes the registered ids into the identity rule`() {
        val relative = "composeApp/src/commonMain/kotlin/ai/rever/boss/components/workspaces/WorkspaceManager.kt"
        val source =
            checkNotNull(
                generateSequence(File(".").absoluteFile) { it.parentFile }
                    .map { File(it, relative) }
                    .firstOrNull { it.isFile }
                    ?.readText(),
            ) { "could not find $relative" }
        val importBody = source.substringAfter("fun importWorkspace(").substringBefore("\n    fun ")
        val call = importBody.substringAfter("withImportableId(", missingDelimiterValue = "")
        val argument = call.substringBefore(")")

        assertTrue(call.isNotEmpty(), "importWorkspace must fix the identity with withImportableId")
        assertTrue(argument.isNotBlank(), "importWorkspace must hand the registered ids to withImportableId")
    }
}
