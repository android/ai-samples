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

package com.example.jetpacker.core.ui

import android.content.Context

/**
 * Validates that a persisted drawable resource ID still resolves in the current APK, falling
 * back to [fallbackRes] when a newer build renumbered `R.drawable.*` IDs across upgrades.
 */
fun resolveValidDrawableRes(context: Context, resId: Int?, fallbackRes: Int? = null): Int? {
  if (context.isDrawableResource(resId)) return resId
  return if (context.isDrawableResource(fallbackRes)) fallbackRes else null
}

private fun Context.isDrawableResource(resId: Int?): Boolean =
  resId != null &&
    resId != 0 &&
    runCatching { resources.getResourceTypeName(resId) == "drawable" }.getOrDefault(false)
