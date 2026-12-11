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

package com.example.jetpacker.feature.home

import android.annotation.SuppressLint
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.jetpacker.core.speech.VoiceInputManager
import com.example.jetpacker.data.itinerary.EventDao
import com.example.jetpacker.data.itinerary.ExpenseDao
import com.example.jetpacker.data.itinerary.TourDetailDao
import com.example.jetpacker.data.trips.DummyData
import com.example.jetpacker.data.trips.Trip
import com.example.jetpacker.data.trips.TripDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * ViewModel responsible for managing and exposing the dashboard list of user trips,
 * and handling database cleanups/initializations.
 */
@HiltViewModel
@SuppressLint("GlobalCoroutineDispatchers")
open class HomeViewModel
@Inject
constructor(
  private val tripDao: TripDao,
  private val eventDao: EventDao,
  private val tourDetailDao: TourDetailDao,
  private val expenseDao: ExpenseDao,
  private val voiceInputManager: VoiceInputManager,
  @param:ApplicationContext private val context: Context? = null,
) : ViewModel() {
  private val _uiState = MutableStateFlow(HomeUiState())
  open val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

  init {
    loadTrips()
    viewModelScope.launch {
      voiceInputManager.uiState.collectLatest { voiceState ->
        _uiState.update { current ->
          current.copy(
            isListening = voiceState.isListening,
            showDialog = voiceState.showDialog,
            statusText = voiceState.statusText,
            transcription = voiceState.transcription,
            partialTranscription = voiceState.partialTranscription,
            translatedTranscription = voiceState.translatedTranscription,
            audioLevel = voiceState.audioLevel,
            transcriptionResult = voiceState.transcriptionResult,
            isError = voiceState.isError,
          )
        }
      }
    }
  }

  private fun loadTrips() {
    viewModelScope.launch {
      tripDao
        .getAllTrips()
        .onStart {
          _uiState.update { current -> current.copy(isLoading = true) }
          // Simulating network or database latency to showcase the loading animation
          delay(1500L)
        }
        .collectLatest { trips ->
          val prefs = context?.getSharedPreferences("jetpacker_prefs", Context.MODE_PRIVATE)
          val hasSeeded = prefs?.getBoolean("has_seeded_trips", false) ?: false
          if (trips.isEmpty() && !hasSeeded) {
            prefs?.edit()?.putBoolean("has_seeded_trips", true)?.apply()
            prepopulateDatabase()
          } else {
            val repairedTrips = repairStaleDemoTrips(trips)
            if (repairedTrips != trips) {
              val changed =
                repairedTrips.zip(trips).mapNotNull { (updated, old) ->
                  if (updated != old) updated else null
                }
              viewModelScope.launch { tripDao.insertTrips(changed) }
            }
            // Sort trips naturally by timestamp
            val sortedTrips = repairedTrips.sortedBy { it.endDate }
            _uiState.update { current -> current.copy(trips = sortedTrips, isLoading = false) }
          }
        }
    }
  }

  private fun repairStaleDemoTrips(trips: List<Trip>): List<Trip> {
    val demoTrips = DummyData.trips.associateBy { it.id }
    return trips.map { trip ->
      val expectedTrip = demoTrips[trip.id] ?: return@map trip
      if (trip.imageRes != expectedTrip.imageRes) {
        trip.copy(imageRes = expectedTrip.imageRes)
      } else {
        trip
      }
    }
  }

  private fun prepopulateDatabase() {
    viewModelScope.launch {
      tripDao.insertTrips(DummyData.trips)
      eventDao.insertEvents(DummyData.events)
      tourDetailDao.insertTourDetails(DummyData.tourDetails)
      DummyData.flightDetails.forEach { eventDao.insertFlightDetail(it) }
      DummyData.hotelDetails.forEach { eventDao.insertHotelDetail(it) }
      DummyData.diningDetails.forEach { eventDao.insertDiningDetail(it) }
      DummyData.museumDetails.forEach { eventDao.insertMuseumDetail(it) }
      DummyData.expenses.forEach { expenseDao.insertExpense(it) }
      DummyData.voiceNotes.forEach { eventDao.insertVoiceNote(it) }
    }
  }

  open fun deleteTrip(trip: Trip) {
    viewModelScope.launch {
      val prefs = context?.getSharedPreferences("jetpacker_prefs", Context.MODE_PRIVATE)
      prefs?.edit()?.putBoolean("has_seeded_trips", true)?.apply()
      eventDao.deleteEventsForTrip(trip.id)
      tripDao.deleteTrip(trip)
    }
  }

  open fun clearAllTrips() {
    viewModelScope.launch {
      val prefs = context?.getSharedPreferences("jetpacker_prefs", Context.MODE_PRIVATE)
      prefs?.edit()?.putBoolean("has_seeded_trips", true)?.apply()
      tripDao.getAllTrips().first().forEach { trip ->
        eventDao.deleteEventsForTrip(trip.id)
        tripDao.deleteTrip(trip)
      }
    }
  }

  open fun restoreDemoTrips() {
    viewModelScope.launch {
      val prefs = context?.getSharedPreferences("jetpacker_prefs", Context.MODE_PRIVATE)
      prefs?.edit()?.putBoolean("has_seeded_trips", true)?.apply()
      prepopulateDatabase()
    }
  }

  open fun setPermissionGranted(granted: Boolean) {
    voiceInputManager.setPermissionGranted(granted)
  }

  open fun handleListenToggle(onPermissionRequired: () -> Unit) {
    voiceInputManager.handleListenToggle(onPermissionRequired)
  }

  open fun clearTranscriptionResult() {
    voiceInputManager.clearTranscriptionResult()
  }

  open fun cancelListening() {
    voiceInputManager.cancelListening()
  }
}
