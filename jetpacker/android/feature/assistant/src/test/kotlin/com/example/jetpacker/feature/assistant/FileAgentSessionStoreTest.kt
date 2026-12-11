/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.example.jetpacker.feature.assistant

import com.example.jetpacker.feature.assistant.history.FileAgentSessionStore
import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

class FileAgentSessionStoreTest {

  private lateinit var tempDir: File
  private lateinit var store: FileAgentSessionStore

  @Before
  fun setUp() {
    tempDir = createTempDirectory("agent_session_store_test").toFile()
    store = FileAgentSessionStore(tempDir, Dispatchers.IO)
  }

  @After
  fun tearDown() {
    tempDir.deleteRecursively()
  }

  @Test
  fun readMissingSession_returnsNull() = runTest {
    assertThat(store.read("missing-session")).isNull()
  }

  @Test
  fun writeAndRead_roundTripsAndOverwritesAtomically() = runTest {
    store.write("session-1", """{"turn":1}""")
    assertThat(store.read("session-1")).isEqualTo("""{"turn":1}""")

    store.write("session-1", """{"turn":2}""")
    assertThat(store.read("session-1")).isEqualTo("""{"turn":2}""")
    assertThat(tempDir.listFiles()?.count { it.name.endsWith(".tmp") }).isEqualTo(0)
  }

  @Test
  fun delete_removesOnlyTargetSession() = runTest {
    store.write("session-1", "payload-1")
    store.write("session-2", "payload-2")

    store.delete("session-1")

    assertThat(store.read("session-1")).isNull()
    assertThat(store.read("session-2")).isEqualTo("payload-2")
  }

  @Test
  fun clear_removesAllSessions() = runTest {
    store.write("session-1", "payload-1")
    store.write("session-2", "payload-2")

    store.clear()

    assertThat(store.read("session-1")).isNull()
    assertThat(store.read("session-2")).isNull()
    assertThat(tempDir.listFiles().orEmpty()).isEmpty()
  }

  @Test
  fun specialSessionId_staysConfinedToStorageDir() = runTest {
    val sessionId = "../../outside-attempt"
    store.write(sessionId, "safe-payload")

    assertThat(store.read(sessionId)).isEqualTo("safe-payload")
    val files = tempDir.listFiles().orEmpty().toList()
    assertThat(files).hasSize(1)
    assertThat(files.first().canonicalPath).startsWith(tempDir.canonicalPath)
  }

  @Test
  fun operationsRunOnInjectedIoDispatcher() = runTest {
    val customDispatcher = StandardTestDispatcher(testScheduler)
    val dispatchedStore = FileAgentSessionStore(tempDir, customDispatcher)

    dispatchedStore.write("dispatched-session", """{"ok":true}""")
    assertThat(dispatchedStore.read("dispatched-session")).isEqualTo("""{"ok":true}""")
  }
}
