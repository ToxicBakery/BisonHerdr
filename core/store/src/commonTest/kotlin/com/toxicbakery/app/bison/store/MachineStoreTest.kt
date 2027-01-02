package com.toxicbakery.app.bison.store

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.ProxyJumpConfig
import com.toxicbakery.app.bison.model.TransportMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MachineStoreTest {

    private fun sampleMachine(
        id: String = "workbox",
        name: String = "workbox",
        hostname: String = "100.64.0.12",
        username: String = "ian",
    ): HostMachine = HostMachine(
        id = id,
        name = name,
        hostname = hostname,
        username = username,
        transportMode = TransportMode.AutoPreferMosh,
    )

    @Test
    fun isLoadedAndAwaitLoadedCompleteAfterDiskRead() = runTest {
        val initialJson = appJson.encodeToString(listOf(sampleMachine()))
        val io = InMemoryStoreIOProvider(mapOf(MachineStore.MACHINES_FILE_NAME to initialJson))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = MachineStore(
            storeIOProvider = io,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )

        assertFalse(store.isLoaded.value)
        assertTrue(store.knownMachines.value.isEmpty())

        store.awaitLoaded()

        assertTrue(store.isLoaded.value)
        assertEquals(1, store.knownMachines.value.size)
        assertEquals("workbox", store.getMachine("workbox")?.name)
    }

    /**
     * An earlier version saved `tailscaleMagicDns` in the ProxyJump settings. This version has no such field, because
     * the bastion resolves the host name. The old file must still load, and the next write must not keep the field.
     */
    @Test
    fun oldMachinesFileWithTailscaleMagicDnsStillLoadsAndTheNextWriteRemovesTheField() = runTest {
        val oldMachinesFile = """
            [{"id":"devbox","name":"Devbox","hostname":"devbox","port":22,"username":"ian",
              "proxyJump":{"bastionHost":"100.64.0.1","bastionPort":22,"bastionUser":"ts","tailscaleMagicDns":true}}]
        """.trimIndent()
        val io = InMemoryStoreIOProvider(mapOf(MachineStore.MACHINES_FILE_NAME to oldMachinesFile))
        val store = MachineStore(
            storeIOProvider = io,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)),
        )
        store.awaitLoaded()

        val machine = assertNotNull(store.getMachine("devbox"))
        assertEquals("devbox", machine.hostname)
        assertEquals(ProxyJumpConfig(bastionHost = "100.64.0.1", bastionPort = 22, bastionUser = "ts"), machine.proxyJump)

        store.updateFontSize("devbox", 15f)
        val written = assertNotNull(io.readText(MachineStore.MACHINES_FILE_NAME))
        assertFalse("tailscaleMagicDns" in written, written)
        assertEquals(listOf(machine.copy(fontSizeSp = 15f)), appJson.decodeFromString<List<HostMachine>>(written))
    }

    @Test
    fun upsertAndRemovePersistAtomicallyWithoutLeavingTempFile() = runTest {
        val io = InMemoryStoreIOProvider()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = MachineStore(
            storeIOProvider = io,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        store.awaitLoaded()

        val workbox = sampleMachine(id = "workbox", name = "Workbox Primary")
        val gpuRig = sampleMachine(id = "gpu-rig", name = "GPU Rig", hostname = "100.64.0.25")
        store.upsertMachine(workbox)
        store.upsertMachine(gpuRig)

        assertEquals(listOf("workbox", "gpu-rig"), store.knownMachines.value.map { it.id })
        assertEquals(setOf(MachineStore.MACHINES_FILE_NAME), io.files.keys)

        // Update existing machine in-place
        store.upsertMachine(workbox.copy(name = "Workbox Updated"))
        assertEquals(2, store.knownMachines.value.size)
        assertEquals("Workbox Updated", store.getMachine("workbox")?.name)

        // Remove machine
        store.removeMachine("workbox")
        assertNull(store.getMachine("workbox"))
        assertEquals(listOf("gpu-rig"), store.knownMachines.value.map { it.id })

        val persisted = appJson.decodeFromString<List<HostMachine>>(
            assertNotNull(io.readText(MachineStore.MACHINES_FILE_NAME))
        )
        assertEquals(listOf("gpu-rig"), persisted.map { it.id })
    }

    @Test
    fun updateFontSizeAndThemeOverridePersistChanges() = runTest {
        val io = InMemoryStoreIOProvider()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = MachineStore(
            storeIOProvider = io,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        store.awaitLoaded()
        store.upsertMachine(sampleMachine(id = "workbox"))

        store.updateFontSize("workbox", 18.5f)
        store.updateThemeOverride("workbox", "tokyo-night")

        val updated = assertNotNull(store.getMachine("workbox"))
        assertEquals(18.5f, updated.fontSizeSp)
        assertEquals("tokyo-night", updated.themeOverrideId)

        // Clear theme override
        store.updateThemeOverride("workbox", null)
        assertNull(store.getMachine("workbox")?.themeOverrideId)
    }

    @Test
    fun corruptJsonIsMovedAsideAndDoesNotBlockCleanWrites() = runTest {
        val corruptPayload = "[{\"id\": \"workbox\", truncated"
        val io = InMemoryStoreIOProvider(mapOf(MachineStore.MACHINES_FILE_NAME to corruptPayload))
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = MachineStore(
            storeIOProvider = io,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        store.awaitLoaded()

        assertTrue(store.isLoaded.value)
        assertTrue(store.knownMachines.value.isEmpty())

        val corruptBackupKey = io.files.keys.single { it.startsWith("${MachineStore.MACHINES_FILE_NAME}.corrupt.") }
        assertEquals(corruptPayload, io.readText(corruptBackupKey))

        // Writing a new machine succeeds while preserving the corrupt backup
        store.upsertMachine(sampleMachine(id = "recovered"))
        assertEquals(corruptPayload, io.readText(corruptBackupKey))
        assertTrue(io.readText(MachineStore.MACHINES_FILE_NAME)?.contains("recovered") == true)
    }

    @Test
    fun failedCorruptQuarantineBlocksWritesToPreserveUserData() = runTest {
        val corruptPayload = "{invalid-json"
        val backing = InMemoryStoreIOProvider(mapOf(MachineStore.MACHINES_FILE_NAME to corruptPayload))
        val failingIo = object : StoreIOProvider by backing {
            override fun moveCorruptAside(fileName: String) {
                throw IllegalStateException("Disk read-only")
            }
        }
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = MachineStore(
            storeIOProvider = failingIo,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        store.awaitLoaded()

        store.upsertMachine(sampleMachine(id = "new-host"))
        assertEquals(corruptPayload, backing.readText(MachineStore.MACHINES_FILE_NAME))
    }

    @Test
    fun loadMigrationIsPublishedAndWrittenBeforeLoadCompletes() = runTest {
        val original = sampleMachine(name = "old")
        val io = InMemoryStoreIOProvider(
            mapOf(MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(original))),
        )
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            loadMigration = { machines -> machines.map { it.copy(name = "migrated") } },
        )

        store.awaitLoaded()

        assertEquals("migrated", store.getMachine("workbox")?.name)
        val writtenJson = assertNotNull(io.textAt(MachineStore.MACHINES_FILE_NAME))
        val written = appJson.decodeFromString<List<HostMachine>>(writtenJson)
        assertEquals(listOf(original.copy(name = "migrated")), written)
    }

    @Test
    fun aLoadMigrationThatChangesAMachineRemovesTheCorruptCopies() = runTest {
        val corruptName = "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000000"
        val io = InMemoryStoreIOProvider(
            mapOf(
                MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(sampleMachine(name = "old"))),
                corruptName to "[{\"password\":\"hunter2\"",
            ),
        )
        // The device marker is present, so this is not the first start.
        val noBackup = InMemoryStoreIOProvider(mapOf(MachineStore.DEVICE_MARKER_FILE_NAME to "0a1b"))
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = noBackup,
            loadMigration = { machines -> machines.map { it.copy(name = "migrated") } },
        )

        store.awaitLoaded()

        assertNull(io.textAt(corruptName))
        assertEquals(setOf(MachineStore.MACHINES_FILE_NAME), io.files.keys)
    }

    @Test
    fun aLoadMigrationWithNoChangeKeepsTheCorruptCopies() = runTest {
        val corruptName = "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000000"
        val io = InMemoryStoreIOProvider(
            mapOf(
                MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(sampleMachine())),
                corruptName to "{",
            ),
        )
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            loadMigration = { machines -> machines },
        )

        store.awaitLoaded()

        assertNotNull(io.textAt(corruptName))
    }

    @Test
    fun aFailedLoadMigrationKeepsTheLoadedMachines() = runTest {
        val original = sampleMachine()
        val originalJson = appJson.encodeToString(listOf(original))
        val io = InMemoryStoreIOProvider(mapOf(MachineStore.MACHINES_FILE_NAME to originalJson))
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            loadMigration = { throw IllegalStateException("no key store") },
        )

        store.awaitLoaded()

        assertEquals(listOf(original), store.knownMachines.value)
        assertEquals(originalJson, io.textAt(MachineStore.MACHINES_FILE_NAME))
    }

    @Test
    fun firstStartWithMachinesSetsRestoredRemovesCorruptCopiesAndWritesTheMarker() = runTest {
        val io = InMemoryStoreIOProvider(
            mapOf(
                MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(sampleMachine())),
                "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000000" to "[{\"password\":\"hunter2\"",
                "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000001" to "{",
                "settings.json" to "{}",
            ),
        )
        val noBackup = InMemoryStoreIOProvider()
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = noBackup,
        )

        store.awaitLoaded()

        assertTrue(store.restoredFromBackup.value)
        assertEquals(setOf(MachineStore.MACHINES_FILE_NAME, "settings.json"), io.files.keys)
        assertTrue(assertNotNull(noBackup.textAt(MachineStore.DEVICE_MARKER_FILE_NAME)).isNotBlank())
    }

    @Test
    fun firstStartWithoutMachinesWritesTheMarkerAndIsNotARestore() = runTest {
        val noBackup = InMemoryStoreIOProvider()
        val store = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = noBackup,
        )

        store.awaitLoaded()

        assertFalse(store.restoredFromBackup.value)
        assertNotNull(noBackup.textAt(MachineStore.DEVICE_MARKER_FILE_NAME))
    }

    @Test
    fun aLoadWithTheMarkerIsNotARestoreAndKeepsTheCorruptCopies() = runTest {
        val corruptName = "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000000"
        val io = InMemoryStoreIOProvider(
            mapOf(
                MachineStore.MACHINES_FILE_NAME to appJson.encodeToString(listOf(sampleMachine())),
                corruptName to "{",
            ),
        )
        val noBackup = InMemoryStoreIOProvider(mapOf(MachineStore.DEVICE_MARKER_FILE_NAME to "0a1b"))
        val store = MachineStore(
            storeIOProvider = io,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = noBackup,
        )

        store.awaitLoaded()

        assertFalse(store.restoredFromBackup.value)
        assertNotNull(io.textAt(corruptName))
        assertEquals("0a1b", noBackup.textAt(MachineStore.DEVICE_MARKER_FILE_NAME))
    }

    @Test
    fun withoutANoBackupDirectoryTheStoreKeepsTheCorruptCopies() = runTest {
        val corruptName = "${MachineStore.MACHINES_FILE_NAME}.corrupt.1700000000000"
        val io = InMemoryStoreIOProvider(mapOf(corruptName to "{"))
        val store = MachineStore(storeIOProvider = io, dispatcher = UnconfinedTestDispatcher(testScheduler))

        store.awaitLoaded()

        assertFalse(store.restoredFromBackup.value)
        assertNotNull(io.textAt(corruptName))
    }

    @Test
    fun deleteCorruptCopiesRemovesOnlyTheCopiesOfTheFile() {
        val io = InMemoryStoreIOProvider(
            mapOf(
                "machines.json" to "[]",
                "machines.json.corrupt.1" to "{",
                "settings.json.corrupt.1" to "{",
            ),
        )

        io.deleteCorruptCopies("machines.json")

        assertEquals(setOf("machines.json", "settings.json.corrupt.1"), io.files.keys)
    }

    @Test
    fun noOpMutationsSkipDiskWritesAndIndexStaysAccurate() = runTest {
        var writeCount = 0
        val backing = InMemoryStoreIOProvider()
        val countingIo = object : StoreIOProvider by backing {
            override fun writeAtomic(fileName: String, content: String) {
                writeCount++
                backing.writeAtomic(fileName, content)
            }
        }
        val store = MachineStore(
            storeIOProvider = countingIo,
            json = appJson,
            scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)),
        )
        store.awaitLoaded()

        val workbox = sampleMachine(id = "workbox")
        store.upsertMachine(workbox)
        assertEquals(1, writeCount)
        assertEquals(workbox, store.getMachine("workbox"))

        // Identical upsert, clamped no-op font size, identical theme override, and absent remove perform no write.
        store.upsertMachine(workbox)
        store.updateFontSize("workbox", HostMachine.DEFAULT_FONT_SIZE_SP)
        store.updateThemeOverride("workbox", null)
        store.removeMachine("missing-id")
        assertEquals(1, writeCount)

        // Clamp limit writes once, then skips repeated values past the limit.
        store.updateFontSize("workbox", 99f)
        assertEquals(2, writeCount)
        assertEquals(MachineStore.MAX_FONT_SIZE_SP, store.getMachine("workbox")?.fontSizeSp)

        store.updateFontSize("workbox", 120f)
        assertEquals(2, writeCount)

        store.removeMachine("workbox")
        assertEquals(3, writeCount)
        assertNull(store.getMachine("workbox"))
    }

    @Test
    fun installIdReadsExistingMarkerGeneratesOnFirstStartAndFallsBackWithoutMarkerStore() = runTest {
        val existingNoBackup = InMemoryStoreIOProvider(mapOf(MachineStore.DEVICE_MARKER_FILE_NAME to "  0a1b2c3d \n"))
        val existingStore = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = existingNoBackup,
        )
        assertEquals("0a1b2c3d", existingStore.awaitInstallId())
        assertEquals("0a1b2c3d", existingStore.installId.value)

        val freshNoBackup = InMemoryStoreIOProvider()
        val freshStore = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = freshNoBackup,
        )
        val created = freshStore.awaitInstallId()
        assertTrue(created.isNotBlank())
        assertEquals(created, freshStore.installId.value)
        assertEquals(created, freshNoBackup.textAt(MachineStore.DEVICE_MARKER_FILE_NAME))

        val blankNoBackup = InMemoryStoreIOProvider(mapOf(MachineStore.DEVICE_MARKER_FILE_NAME to "   \n"))
        val repairedStore = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            noBackupStoreIOProvider = blankNoBackup,
        )
        val repaired = repairedStore.awaitInstallId()
        assertTrue(repaired.isNotBlank())
        assertEquals(repaired, blankNoBackup.textAt(MachineStore.DEVICE_MARKER_FILE_NAME))

        val noMarkerStore = MachineStore(
            storeIOProvider = InMemoryStoreIOProvider(),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val fallback = noMarkerStore.awaitInstallId()
        assertTrue(fallback.isNotBlank())
        assertNull(noMarkerStore.installId.value)
        assertEquals(fallback, noMarkerStore.awaitInstallId())
    }
}
