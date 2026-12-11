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

package com.example.jetpacker.feature.assistant.history

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.google.mlkit.genai.agent.AgentSessionStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * App-private file-backed [AgentSessionStore] persisting serialized [com.google.mlkit.genai.agent.AgentSession]
 * payloads across application restarts.
 *
 * Session IDs are SHA-256 hashed for filenames to prevent path traversal and filesystem length
 * issues, and writes use a temp-file + atomic move pattern so crashes never leave partial JSON.
 */
@Singleton
class FileAgentSessionStore
@VisibleForTesting
internal constructor(
  private val storageDir: File,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AgentSessionStore {

  @Inject
  constructor(
    @ApplicationContext context: Context,
  ) : this(File(context.filesDir, SESSIONS_DIR_NAME), Dispatchers.IO)

  private val mutex = Mutex()

  override suspend fun read(sessionId: String): String? {
    if (sessionId.isBlank()) return null
    return withContext(ioDispatcher) {
      mutex.withLock {
        val file = sessionFile(sessionId)
        if (file.isFile) file.readText(Charsets.UTF_8) else null
      }
    }
  }

  override suspend fun write(sessionId: String, serializedSession: String) {
    if (sessionId.isBlank()) return
    withContext(ioDispatcher) {
      mutex.withLock {
        if (!storageDir.exists()) {
          storageDir.mkdirs()
        }
        val target = sessionFile(sessionId)
        val temp = File(storageDir, "${hashedKey(sessionId)}.tmp")
        try {
          temp.writeText(serializedSession, Charsets.UTF_8)
          try {
            Files.move(
              temp.toPath(),
              target.toPath(),
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.ATOMIC_MOVE,
            )
          } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
          }
        } catch (t: Throwable) {
          temp.delete()
          throw t
        }
      }
    }
  }

  override suspend fun delete(sessionId: String) {
    if (sessionId.isBlank()) return
    withContext(ioDispatcher) {
      mutex.withLock {
        sessionFile(sessionId).delete()
        File(storageDir, "${hashedKey(sessionId)}.tmp").delete()
      }
    }
  }

  override suspend fun clear() {
    withContext(ioDispatcher) {
      mutex.withLock {
        storageDir.listFiles()?.forEach { file ->
          if (file.isFile && (file.name.endsWith(".json") || file.name.endsWith(".tmp"))) {
            file.delete()
          }
        }
      }
    }
  }

  private fun sessionFile(sessionId: String): File =
    File(storageDir, "${hashedKey(sessionId)}.json")

  private fun hashedKey(sessionId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(sessionId.toByteArray(Charsets.UTF_8))
    return digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
  }

  companion object {
    private const val SESSIONS_DIR_NAME = "agent_sessions"
  }
}
