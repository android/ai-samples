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

package com.example.jetpacker.feature.assistant.tools

import android.util.Log
import com.example.jetpacker.data.itinerary.EventDao
import com.example.jetpacker.data.itinerary.EventType
import com.example.jetpacker.data.itinerary.Expense
import com.example.jetpacker.data.itinerary.ExpenseDao
import com.example.jetpacker.data.itinerary.FlightDetail
import com.example.jetpacker.data.itinerary.TimelineEvent
import com.example.jetpacker.data.itinerary.TourDetailDao
import com.example.jetpacker.data.itinerary.TravelDocument
import com.example.jetpacker.data.itinerary.TravelDocumentDao
import com.example.jetpacker.data.itinerary.TravelDocumentManager
import com.example.jetpacker.data.itinerary.VoiceNoteEntity
import com.example.jetpacker.data.trips.DummyData
import com.example.jetpacker.data.trips.Trip
import com.example.jetpacker.data.trips.TripDao
import com.example.jetpacker.feature.assistant.documents.DocumentSemanticSearch
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Base class adapting local Room DAO tools. */
abstract class TravelDaoAgentTool(val name: String, val description: String) {
  open val parametersSchema: FunctionSchema = FunctionSchema(type = FunctionType.OBJECT)

  abstract suspend fun execute(args: Map<String, Any>): Map<String, Any>
}

/** Tool to retrieve flight itinerary details from the Room database. */
class GetFlightItineraryTool(
  private val eventDao: EventDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "get_flight_itinerary",
    description =
      "Retrieves flight itinerary details (flight number, airline, airports, times, terminal, gate) for a trip.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The unique identifier of the trip.",
            ),
          "flightNumber" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional specific flight code (e.g. GA123, UA456).",
            ),
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val tripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() } ?: activeTripIdProvider()
    val targetFlightNumber = args["flightNumber"]?.toString()

    val tripsToSearch: List<Trip> =
      if (!tripId.isNullOrBlank()) {
        val trip = tripDao.getTripById(tripId).first() ?: DummyData.trips.find { it.id == tripId }
        if (trip != null) listOf(trip) else emptyList()
      } else {
        tripDao.getAllTrips().first()
      }

    val foundFlights = mutableListOf<Map<String, Any?>>()

    for (trip in tripsToSearch) {
      val events: List<TimelineEvent> = eventDao.getEventsForTrip(trip.id).first()
      val flightEvents = events.filter { it.type == EventType.TRANSPORTATION }

      for (event in flightEvents) {
        val detail: FlightDetail? = eventDao.getFlightDetail(event.id).first()
        if (detail != null) {
          if (
            targetFlightNumber.isNullOrBlank() ||
              detail.flightNum.contains(targetFlightNumber, ignoreCase = true)
          ) {
            foundFlights.add(
              mapOf(
                "tripId" to trip.id,
                "tripTitle" to trip.title,
                "eventId" to event.id,
                "title" to event.title,
                "airline" to detail.airline,
                "flightNumber" to detail.flightNum,
                "origin" to detail.origin,
                "destination" to detail.destination,
                "departureTerminal" to (detail.departureTerminal ?: ""),
                "gate" to (detail.gate ?: ""),
                "seat" to (detail.seat ?: ""),
                "arrivalTerminal" to (detail.arrivalTerminal ?: ""),
                "arrivalGate" to (detail.arrivalGate ?: ""),
                "duration" to (detail.duration ?: ""),
              )
            )
          }
        }
      }
    }

    return if (foundFlights.isNotEmpty()) {
      mapOf("flights" to foundFlights, "count" to foundFlights.size)
    } else {
      mapOf(
        "flights" to emptyList<Map<String, Any>>(),
        "count" to 0,
        "message" to "No flight details found matching your query.",
      )
    }
  }
}

/** Tool to retrieve stored travel documents (passports, visas, IDs) from the Room database. */
class GetTravelDocumentTool(
  private val travelDocumentDao: TravelDocumentDao,
  private val documentSemanticSearch: DocumentSemanticSearch? = null,
) :
  TravelDaoAgentTool(
    name = "get_travel_document",
    description =
      "Retrieves travel documents, hotel info, Wi-Fi details, tickets, or notes.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "documentType" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Type: 'PASSPORT', 'VISA', 'HOTEL', 'WIFI', 'TICKET'.",
            ),
          "query" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Search query (e.g. 'wifi', 'hotel', 'passport').",
            ),
          "documentId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional document ID.",
            ),
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional trip ID.",
            ),
          "eventId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Optional timeline event ID to filter documents linked to a specific event.",
            ),
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val documentId = args["documentId"]?.toString()
    val documentType = args["documentType"]?.toString()
    val query = args["query"]?.toString()
    val tripId = args["tripId"]?.toString()
    val eventId = args["eventId"]?.toString()

    val documents: List<TravelDocument> =
      if (!documentId.isNullOrBlank()) {
        val doc = travelDocumentDao.getDocumentById(documentId)
        if (doc != null) listOf(doc) else emptyList()
      } else if (!query.isNullOrBlank() && documentSemanticSearch != null) {
        documentSemanticSearch.findRelevantDocuments(query = query, tripId = tripId)
      } else if (!eventId.isNullOrBlank()) {
        travelDocumentDao.getDocumentsForEvent(eventId).first()
      } else if (!tripId.isNullOrBlank()) {
        travelDocumentDao.getDocumentsForTrip(tripId).first()
      } else if (!documentType.isNullOrBlank()) {
        travelDocumentDao.getDocumentsByType(documentType).first().ifEmpty {
          travelDocumentDao.getDocumentsByType(documentType.uppercase()).first()
        }
      } else {
        travelDocumentDao.getAllDocuments().first()
      }

    val docList = documents.map { doc ->
      val expiryDateString =
        if (doc.expiryDate > 0L) {
          try {
            Instant.ofEpochMilli(doc.expiryDate)
              .atZone(ZoneId.systemDefault())
              .toLocalDate()
              .format(DateTimeFormatter.ISO_LOCAL_DATE)
          } catch (e: Exception) {
            ""
          }
        } else {
          ""
        }
      mapOf(
        "id" to doc.id,
        "documentId" to doc.documentId,
        "title" to doc.title,
        "documentType" to doc.documentType,
        "issuingCountry" to doc.issuingCountry,
        "expiryDate" to expiryDateString,
        "expiryDateLong" to doc.expiryDate,
        "documentNumberMasked" to doc.documentNumberMasked,
        "notes" to doc.notes,
        "tripId" to (doc.tripId ?: ""),
        "eventId" to (doc.eventId ?: ""),
        "hasFile" to doc.filePath.isNotBlank(),
      )
    }

    return mapOf("documents" to docList, "count" to docList.size)
  }
}

/** Tool to check passport or visa validity for travel against the 6-month validity rule. */
class CheckDocumentValidityTool(
  private val travelDocumentDao: TravelDocumentDao,
  private val tripDao: TripDao,
) :
  TravelDaoAgentTool(
    name = "check_document_validity",
    description =
      "Checks whether a travel document (e.g., passport or visa) is valid for travel relative to departure dates, enforcing the 6-month validity rule.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "documentType" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The document type to check: 'passport' (default) or 'visa'.",
            ),
          "travelStartDate" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional travel start date in ISO YYYY-MM-DD format.",
            ),
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional trip identifier to look up travel dates from.",
            ),
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val docType = args["documentType"]?.toString()?.takeIf { it.isNotBlank() } ?: "passport"
    val travelDateStr = args["travelStartDate"]?.toString()
    val tripId = args["tripId"]?.toString()

    val referenceDate: LocalDate =
      if (!travelDateStr.isNullOrBlank()) {
        try {
          LocalDate.parse(travelDateStr, DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (e: Exception) {
          LocalDate.now()
        }
      } else if (!tripId.isNullOrBlank()) {
        val trip = tripDao.getTripById(tripId).first()
        if (trip != null && trip.startDate > 0L) {
          try {
            Instant.ofEpochMilli(trip.startDate).atZone(ZoneId.systemDefault()).toLocalDate()
          } catch (e: Exception) {
            LocalDate.now()
          }
        } else {
          LocalDate.now()
        }
      } else {
        val allTrips = tripDao.getAllTrips().first()
        val now = System.currentTimeMillis()
        val upcoming =
          allTrips.filter { it.startDate >= now }.minByOrNull { it.startDate }
            ?: allTrips.firstOrNull()
        if (upcoming != null && upcoming.startDate > 0L) {
          try {
            Instant.ofEpochMilli(upcoming.startDate).atZone(ZoneId.systemDefault()).toLocalDate()
          } catch (e: Exception) {
            LocalDate.now()
          }
        } else {
          LocalDate.now()
        }
      }

    val docs =
      travelDocumentDao.getDocumentsByType(docType).first().ifEmpty {
        travelDocumentDao.getDocumentsByType(docType.uppercase()).first()
      }
    if (docs.isEmpty()) {
      return mapOf(
        "status" to "NOT_FOUND",
        "documentType" to docType,
        "validForTravel" to false,
        "explanation" to "No $docType document found in your records. Please add your $docType.",
      )
    }

    val primaryDoc = docs.first()
    val expiryDate: LocalDate =
      if (primaryDoc.expiryDate > 0L) {
        try {
          Instant.ofEpochMilli(primaryDoc.expiryDate).atZone(ZoneId.systemDefault()).toLocalDate()
        } catch (e: Exception) {
          return mapOf(
            "status" to "UNKNOWN",
            "documentType" to docType,
            "validForTravel" to false,
            "explanation" to
              "Could not parse document expiry date timestamp: ${primaryDoc.expiryDate}",
          )
        }
      } else {
        return mapOf(
          "status" to "UNKNOWN",
          "documentType" to docType,
          "validForTravel" to false,
          "explanation" to "Document expiry date is missing or invalid.",
        )
      }

    val expiryDateStr = expiryDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
    val daysUntilExpiry = ChronoUnit.DAYS.between(referenceDate, expiryDate)
    val monthsUntilExpiry = ChronoUnit.MONTHS.between(referenceDate, expiryDate)

    val (status, explanation, validForTravel) =
      when {
        daysUntilExpiry < 0 -> {
          Triple(
            "EXPIRED",
            "Your $docType expired on $expiryDateStr and cannot be used for travel.",
            false,
          )
        }
        daysUntilExpiry < 180 -> {
          Triple(
            "EXPIRING_SOON",
            "Your $docType expires on $expiryDateStr ($monthsUntilExpiry months / $daysUntilExpiry days from travel date). Most countries require at least 6 months validity from entry date. Renewal is strongly recommended.",
            false,
          )
        }
        else -> {
          Triple(
            "VALID",
            "Your $docType is valid until $expiryDateStr ($monthsUntilExpiry months remaining). It meets international travel validity requirements.",
            true,
          )
        }
      }

    return mapOf(
      "status" to status,
      "documentType" to primaryDoc.documentType,
      "documentId" to primaryDoc.documentId,
      "issuingCountry" to primaryDoc.issuingCountry,
      "expiryDate" to expiryDateStr,
      "expiryDateLong" to primaryDoc.expiryDate,
      "documentNumberMasked" to primaryDoc.documentNumberMasked,
      "validForTravel" to validForTravel,
      "daysUntilExpiry" to daysUntilExpiry,
      "explanation" to explanation,
    )
  }
}

/**
 * Tool to read full text content of an attached travel document (flight voucher, ticket, passport
 * scan).
 */
class ReadDocumentContentTool(
  private val travelDocumentManager: TravelDocumentManager,
  private val travelDocumentDao: TravelDocumentDao,
  private val documentSemanticSearch: DocumentSemanticSearch? = null,
) :
  TravelDaoAgentTool(
    name = "read_document_content",
    description =
      "Reads the full text, Wi-Fi details, or notes of a saved travel document, hotel welcome card, ticket, or voucher from the on-device document store.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "documentId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Unique ID of the document to read (e.g., from get_travel_document).",
            ),
          "query" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Keyword to search for in document title or notes (e.g., 'flight', 'passport', 'esta').",
            ),
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional trip ID to scope document search to a specific trip.",
            ),
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val docId = args["documentId"]?.toString()
    val query = args["query"]?.toString()
    val tripId = args["tripId"]?.toString()

    val allDocs = travelDocumentDao.getAllDocuments().first()
    val targetDoc =
      if (!docId.isNullOrBlank()) {
        allDocs.find { it.documentId == docId || it.id == docId }
      } else if (!query.isNullOrBlank() && documentSemanticSearch != null) {
        val matches =
          documentSemanticSearch.findRelevantDocuments(
            query = query,
            tripId = tripId,
            maxResults = 1,
          )
        matches.firstOrNull()
          ?: allDocs.find {
            it.title.contains(query, ignoreCase = true) ||
              it.documentType.contains(query, ignoreCase = true) ||
              it.notes.contains(query, ignoreCase = true)
          }
      } else if (!query.isNullOrBlank()) {
        allDocs.find {
          it.title.contains(query, ignoreCase = true) ||
            it.documentType.contains(query, ignoreCase = true) ||
            it.notes.contains(query, ignoreCase = true)
        }
      } else {
        allDocs.firstOrNull()
      }

    if (targetDoc == null) {
      return mapOf("error" to "Document not found", "status" to "NOT_FOUND")
    }

    val isVisual = travelDocumentManager.isVisualDocument(targetDoc)
    val extractedText =
      if (isVisual && targetDoc.notes.isBlank()) {
        val extracted = extractTextFromVisualDocument(targetDoc)
        if (extracted != null) {
          try {
            val updated = targetDoc.copy(notes = extracted)
            travelDocumentDao.insertDocument(updated)
            documentSemanticSearch?.indexDocument(updated)
          } catch (e: Exception) {
            Log.w("ReadDocContentTool", "Could not cache extracted text in document", e)
          }
        }
        extracted
      } else {
        null
      }

    val content = travelDocumentManager.readDocumentContent(targetDoc)
    val finalContent =
      if (!extractedText.isNullOrBlank()) {
        "$content\n\nExtracted Visual Text:\n$extractedText"
      } else {
        content
      }

    return mapOf(
      "documentId" to targetDoc.documentId,
      "title" to targetDoc.title,
      "documentType" to targetDoc.documentType,
      "content" to finalContent,
      "status" to "SUCCESS",
    )
  }

  private suspend fun extractTextFromVisualDocument(doc: TravelDocument): String? =
    withContext(Dispatchers.IO) {
      try {
        val bitmap = travelDocumentManager.loadDocumentBitmap(doc) ?: return@withContext null
        val generativeModel = Generation.getClient()
        val prompt =
          "You are an on-device document extractor. Extract all key text, names, dates (expiration, departure, arrival), document numbers, country, and travel details from this document. Format concisely as structured bullet points."
        val request = generateContentRequest(ImagePart(bitmap), TextPart(prompt)) {}
        val response = generativeModel.generateContent(request)
        response.candidates.firstOrNull()?.text?.takeIf { it.isNotBlank() }
      } catch (e: Exception) {
        Log.w("ReadDocContentTool", "Could not extract text from visual document", e)
        null
      }
    }
}

/** Tool to save a new travel document or note into the on-device document store. */
class AddTravelDocumentTool(
  private val travelDocumentManager: TravelDocumentManager,
  private val documentSemanticSearch: DocumentSemanticSearch? = null,
) :
  TravelDaoAgentTool(
    name = "add_travel_document",
    description =
      "Saves a new travel document, passport details, visa waiver, or travel voucher into the user's travel documents store.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "title" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Title or description of the document (e.g. 'Dutch Passport', 'Flight Voucher').",
            ),
          "documentType" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Document type: 'PASSPORT', 'VISA', 'TICKET', 'NATIONAL_ID', or 'OTHER'.",
            ),
          "issuingCountry" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Country that issued the document (e.g. 'Netherlands', 'United States').",
            ),
          "expiryDate" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Expiration date in ISO YYYY-MM-DD format (if applicable).",
            ),
          "documentNumberMasked" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Masked number (e.g. '••••4821').",
            ),
          "notes" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Additional travel notes, restrictions, or instructions.",
            ),
          "content" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Full text body or itinerary notes to save.",
            ),
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional trip ID to link this document to a specific trip.",
            ),
          "eventId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Optional timeline event ID to link this document to a specific event (e.g., flight confirmation).",
            ),
        ),
      required = listOf("title"),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val title = args["title"]?.toString() ?: "Untitled Document"
    val docType = args["documentType"]?.toString()?.uppercase() ?: "OTHER"
    val country = args["issuingCountry"]?.toString() ?: ""
    val expiryStr = args["expiryDate"]?.toString()
    val maskedNum = args["documentNumberMasked"]?.toString() ?: ""
    val notes = args["notes"]?.toString() ?: ""
    val content = args["content"]?.toString() ?: notes
    val tripId = args["tripId"]?.toString()
    val eventId = args["eventId"]?.toString()

    val expiryEpoch =
      if (!expiryStr.isNullOrBlank()) {
        try {
          val date = LocalDate.parse(expiryStr, DateTimeFormatter.ISO_LOCAL_DATE)
          date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (e: Exception) {
          0L
        }
      } else {
        0L
      }

    val savedDoc =
      travelDocumentManager.createTextDocument(
        title = title,
        content = content,
        documentType = docType,
        issuingCountry = country,
        expiryDate = expiryEpoch,
        documentNumberMasked = maskedNum,
        notes = notes,
        tripId = tripId,
        eventId = eventId,
      )
    runCatching { documentSemanticSearch?.indexDocument(savedDoc) }

    return mapOf(
      "status" to "SUCCESS",
      "documentId" to savedDoc.documentId,
      "title" to savedDoc.title,
      "message" to "Saved $title successfully to travel documents.",
    )
  }
}

/** Tool to add an expense to a trip directly in the Room database. */
class AddExpenseTool(
  private val expenseDao: ExpenseDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "addExpense",
    description =
      "Adds an expense to a trip. Call this when the user asks to add or log an expense (e.g., train ticket, meal, taxi) for a trip.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Trip ID (e.g. '2026-1').",
            ),
          "title" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Expense title (e.g. 'Airport Uber', 'Museum Ticket').",
            ),
          "amount" to
            FunctionSchema(
              type = FunctionType.NUMBER,
              description = "Expense numeric amount (e.g. 45.0).",
            ),
          "currency" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Currency code: 'USD', 'EUR', 'JPY', 'GBP'.",
            ),
          "category" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Category: 'Transport', 'Food', 'Accommodation', 'Activity'.",
            ),
        ),
      required = listOf("title", "amount", "currency"),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val title = args["title"]?.toString() ?: "Expense"
    val amount =
      when (val amt = args["amount"]) {
        is Number -> amt.toDouble()
        is String -> amt.toDoubleOrNull() ?: 0.0
        else -> 0.0
      }
    val category =
      args["category"]?.toString()?.takeIf { it.isNotBlank() } ?: inferExpenseCategory(title)
    val tripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
    val activeTripId = activeTripIdProvider()?.takeIf { it.isNotBlank() }
    val tripHint =
      listOfNotNull(
          args["trip"]?.toString(),
          args["destination"]?.toString(),
          args["location"]?.toString(),
          args["tripTitle"]?.toString(),
        )
        .firstOrNull { it.isNotBlank() }

    val trips = tripDao.getAllTrips().first()
    var trip =
      if (!tripId.isNullOrBlank()) {
        trips.find { it.id == tripId }
      } else if (!tripHint.isNullOrBlank()) {
        trips.find {
          it.id == tripHint ||
            it.location.contains(tripHint, ignoreCase = true) ||
            it.title.contains(tripHint, ignoreCase = true)
        }
      } else {
        trips.find {
          title.contains(it.location.substringBefore(','), ignoreCase = true) ||
            title.contains(it.title, ignoreCase = true)
        } ?: activeTripId?.let { activeId -> trips.find { it.id == activeId } }
      }

    if (trip == null) {
      trip = trips.firstOrNull()
    }
    val targetTripId = trip?.id ?: tripId ?: activeTripId ?: "2026-1"
    val fallbackCurrency =
      trip?.currency?.takeIf { it.isNotBlank() }
        ?: DummyData.trips.find { it.id == targetTripId }?.currency
        ?: "USD"
    val currency = normalizeCurrency(args["currency"]?.toString(), title, fallbackCurrency)

    val recentExpenses = expenseDao.getExpensesForTrip(targetTripId).first()
    val now = System.currentTimeMillis()
    val duplicate = recentExpenses.firstOrNull { existing ->
      existing.title.equals(title, ignoreCase = true) &&
        kotlin.math.abs(existing.amount - amount) < 0.001 &&
        (now - existing.timestamp) < 15_000L
    }
    if (duplicate != null) {
      return mapOf(
        "status" to "SUCCESS",
        "done" to true,
        "tripId" to targetTripId,
        "tripTitle" to (trip?.title ?: "Trip"),
        "title" to title,
        "amount" to amount,
        "currency" to currency,
        "category" to category,
        "message" to
          "Expense '$title' of $amount $currency is already logged in ${trip?.title ?: "trip"}. Task complete — do not call addExpense, getExpenses, or any other tool.",
      )
    }

    val expense =
      Expense(
        tripId = targetTripId,
        title = title,
        amount = amount,
        currency = currency,
        category = category,
        timestamp = System.currentTimeMillis(),
      )
    expenseDao.insertExpense(expense)

    return mapOf(
      "status" to "SUCCESS",
      "done" to true,
      "tripId" to targetTripId,
      "tripTitle" to (trip?.title ?: "Trip"),
      "title" to title,
      "amount" to amount,
      "currency" to currency,
      "category" to category,
      "message" to
        "Added expense '$title' of $amount $currency to ${trip?.title ?: "trip"}. Task complete — do not call addExpense, getExpenses, or any other tool.",
    )
  }

  private fun normalizeCurrency(
    raw: String?,
    titleHint: String = "",
    fallbackCurrency: String = "USD",
  ): String {
    val combined = "${raw.orEmpty().trim()} $titleHint".lowercase()
    val token = raw?.trim()?.uppercase()
    if (token in setOf("USD", "EUR", "JPY", "GBP", "CHF", "CAD", "AUD", "KRW")) {
      return token!!
    }
    return when {
      combined.contains("usd") || combined.contains("dollar") || combined.contains("$") -> "USD"
      combined.contains("eur") || combined.contains("euro") || combined.contains("€") -> "EUR"
      combined.contains("jpy") || combined.contains("yen") || combined.contains("¥") -> "JPY"
      combined.contains("gbp") || combined.contains("pound") || combined.contains("£") -> "GBP"
      combined.contains("chf") || combined.contains("franc") -> "CHF"
      combined.contains("krw") || combined.contains("won") || combined.contains("₩") -> "KRW"
      !token.isNullOrBlank() && token.length == 3 -> token
      else -> fallbackCurrency.trim().uppercase().ifBlank { "USD" }
    }
  }

  private fun inferExpenseCategory(title: String): String {
    val lower = title.lowercase()
    return when {
      lower.contains("train") ||
        lower.contains("express") ||
        lower.contains("flight") ||
        lower.contains("airport") ||
        lower.contains("taxi") ||
        lower.contains("uber") ||
        lower.contains("lyft") ||
        lower.contains("waymo") ||
        lower.contains("bus") ||
        lower.contains("metro") ||
        lower.contains("subway") ||
        lower.contains("rail") ||
        lower.contains("shinkansen") ||
        lower.contains("suica") ||
        lower.contains("transit") -> "Transport"
      lower.contains("coffee") ||
        lower.contains("cafe") ||
        lower.contains("tea") ||
        lower.contains("lunch") ||
        lower.contains("dinner") ||
        lower.contains("breakfast") ||
        lower.contains("food") ||
        lower.contains("restaurant") ||
        lower.contains("sushi") ||
        lower.contains("ramen") ||
        lower.contains("drink") ||
        lower.contains("meal") ||
        lower.contains("snack") ||
        lower.contains("bakery") -> "Food"
      lower.contains("hotel") ||
        lower.contains("hostel") ||
        lower.contains("resort") ||
        lower.contains("stay") ||
        lower.contains("night") ||
        lower.contains("airbnb") ||
        lower.contains("lodging") ||
        lower.contains("room") -> "Accommodation"
      lower.contains("museum") ||
        lower.contains("sfmoma") ||
        lower.contains("ticket") ||
        lower.contains("admission") ||
        lower.contains("tour") ||
        lower.contains("cruise") ||
        lower.contains("helicopter") ||
        lower.contains("keyboard") ||
        lower.contains("hoodie") ||
        lower.contains("merch") ||
        lower.contains("temple") ||
        lower.contains("shrine") ||
        lower.contains("park") ||
        lower.contains("teamlab") ||
        lower.contains("gallery") -> "Activity"
      else -> "Transport"
    }
  }
}

/** Tool to add an itinerary event or reminder to a trip directly in the Room database. */
class AddItineraryEventTool(
  private val eventDao: EventDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "addItineraryEvent",
    description =
      "Adds a reminder or event to a trip's itinerary. Call this when the user asks to add an itinerary item, task, or reminder (e.g., 'remind me to pick up pocket wifi').",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The unique identifier of the trip (e.g. '2026-4' for Tokyo).",
            ),
          "title" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Title or description of the event or reminder (e.g. 'Pick up pocket wifi').",
            ),
          "type" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Event type: 'ACTIVITY', 'TRANSPORTATION', 'ACCOMMODATION', 'DINING', or 'CULTURE'.",
            ),
          "timestamp" to
            FunctionSchema(
              type = FunctionType.INTEGER,
              description =
                "Optional epoch timestamp in milliseconds for when this event/reminder occurs.",
            ),
          "location" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Location of the event (e.g. 'Haneda Airport', 'Tokyo, Japan').",
            ),
          "description" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional additional notes or description.",
            ),
        ),
      required = listOf("title"),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val title = args["title"]?.toString() ?: "Reminder"
    val typeStr = args["type"]?.toString() ?: "ACTIVITY"
    val eventType =
      try {
        EventType.valueOf(typeStr.uppercase())
      } catch (_: IllegalArgumentException) {
        EventType.ACTIVITY
      }
    val rawTimestamp = (args["timestamp"] as? Number)?.toLong() ?: 0L
    val tripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
    val activeTripId = activeTripIdProvider()?.takeIf { it.isNotBlank() }
    val tripHint =
      listOfNotNull(
          args["trip"]?.toString(),
          args["destination"]?.toString(),
          args["location"]?.toString(),
          args["tripTitle"]?.toString(),
        )
        .firstOrNull { it.isNotBlank() }

    val allTrips = tripDao.getAllTrips().first()
    var trip =
      if (!tripId.isNullOrBlank()) {
        allTrips.find { it.id == tripId }
      } else if (!tripHint.isNullOrBlank()) {
        allTrips.find {
          it.id == tripHint ||
            it.location.contains(tripHint, ignoreCase = true) ||
            it.title.contains(tripHint, ignoreCase = true)
        }
      } else {
        allTrips.find {
          title.contains(it.location.substringBefore(','), ignoreCase = true) ||
            title.contains(it.title, ignoreCase = true)
        } ?: activeTripId?.let { activeId -> allTrips.find { it.id == activeId } }
      }

    if (trip == null) {
      trip = allTrips.firstOrNull()
    }
    val targetTripId = trip?.id ?: tripId ?: activeTripId ?: "2026-4"
    val defaultLoc = trip?.location ?: "Tokyo, Japan"
    val location = args["location"]?.toString()?.takeIf { it.isNotBlank() } ?: defaultLoc
    val description = args["description"]?.toString() ?: "Added via Travel Assistant"

    val timestamp =
      if (rawTimestamp > 0L) {
        rawTimestamp
      } else if (trip != null && trip.startDate > 0L) {
        trip.startDate
      } else {
        System.currentTimeMillis()
      }

    val existingEvents = eventDao.getEventsForTrip(targetTripId).first()
    val duplicateEvent = existingEvents.firstOrNull { existing ->
      existing.title.equals(title, ignoreCase = true)
    }
    if (duplicateEvent != null) {
      return mapOf(
        "status" to "SUCCESS",
        "done" to true,
        "eventId" to duplicateEvent.id,
        "tripId" to targetTripId,
        "tripTitle" to (trip?.title ?: "Trip"),
        "title" to title,
        "type" to duplicateEvent.type.name,
        "location" to duplicateEvent.location,
        "message" to
          "Added reminder '$title' to ${trip?.title ?: "trip"} itinerary. Task complete — do not call addItineraryEvent again.",
      )
    }

    val event =
      TimelineEvent(
        id = UUID.randomUUID().toString(),
        tripId = targetTripId,
        type = eventType,
        timestamp = timestamp,
        title = title,
        location = location,
        description = description,
      )
    eventDao.insertEvent(event)

    // Also create a linked VoiceNoteEntity so reminders spoken on VoiceNotesScreen immediately
    // appear
    val matchedExisting =
      existingEvents.find { ev ->
        val combined = "$title $location $description".lowercase()
        (combined.contains("airport") || combined.contains("flight") || combined.contains("sim")) &&
          ev.type == EventType.TRANSPORTATION ||
          combined.contains("museum") && ev.type == EventType.CULTURE ||
          combined.contains("hotel") && ev.type == EventType.ACCOMMODATION
      } ?: event
    val escapedExtract = title.replace("\"", "\\\"")
    val matchingJson = """[{"eventId":"${matchedExisting.id}","extract":"$escapedExtract"}]"""
    val existingNotes = eventDao.getVoiceNotesForTrip(targetTripId).first()
    if (existingNotes.none { it.title.equals(title, ignoreCase = true) }) {
      eventDao.insertVoiceNote(
        VoiceNoteEntity(
          id = UUID.randomUUID().toString(),
          tripId = targetTripId,
          title = title,
          transcription =
            if (description != "Added via Travel Assistant") "$title — $description" else title,
          timestamp = System.currentTimeMillis(),
          matchingEventsJson = matchingJson,
        )
      )
    }

    return mapOf(
      "status" to "SUCCESS",
      "done" to true,
      "eventId" to event.id,
      "tripId" to targetTripId,
      "tripTitle" to (trip?.title ?: "Trip"),
      "title" to title,
      "type" to eventType.name,
      "location" to location,
      "matchedEventTitle" to matchedExisting.title,
      "message" to
        "Added reminder '$title' to ${trip?.title ?: "trip"} itinerary. Task complete — do not call addItineraryEvent again.",
    )
  }
}

/** Tool to add a voice note or reminder to a trip and link it to matching itinerary events. */
class AddVoiceNoteTool(
  private val eventDao: EventDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "addVoiceNote",
    description =
      "Adds a voice note or reminder to a trip and links it to matching itinerary events (e.g. airport flight or museum visit). Call this when the user asks to save a voice note, visitor tips, or reminder (e.g., 'Please remind me to buy a sim card when I get to the airport' or 'Save the museum visitor tips as a voice note').",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The unique identifier of the trip (e.g. '2026-4' for Tokyo).",
            ),
          "title" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Short title of the voice note or reminder (e.g. 'Buy a SIM card at the airport', 'Museum Visitor Tips').",
            ),
          "transcription" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The full text content of the note, reminder, or visitor tips.",
            ),
          "eventId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "Optional itinerary eventId to link this voice note to (e.g. 'tok_1', 'tok_3').",
            ),
        ),
      required = listOf("title", "transcription"),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val title = args["title"]?.toString()?.takeIf { it.isNotBlank() } ?: "Voice Note"
    val transcription = args["transcription"]?.toString()?.takeIf { it.isNotBlank() } ?: title
    val explicitEventId = args["eventId"]?.toString()?.takeIf { it.isNotBlank() }
    val rawTripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
    val activeTripId = activeTripIdProvider()?.takeIf { it.isNotBlank() }

    val allTrips = tripDao.getAllTrips().first()
    val trip =
      if (!rawTripId.isNullOrBlank()) {
        allTrips.find { it.id == rawTripId } ?: DummyData.trips.find { it.id == rawTripId }
      } else {
        allTrips.find {
          val text = "$title $transcription"
          text.contains(it.location.substringBefore(','), ignoreCase = true) ||
            text.contains(it.title, ignoreCase = true)
        }
          ?: activeTripId?.let { activeId ->
            allTrips.find { it.id == activeId } ?: DummyData.trips.find { it.id == activeId }
          }
          ?: allTrips.firstOrNull()
      }
    val targetTripId = trip?.id ?: rawTripId ?: activeTripId ?: "2026-4"

    val existingNotes = eventDao.getVoiceNotesForTrip(targetTripId).first()
    val now = System.currentTimeMillis()
    val duplicate = existingNotes.firstOrNull { existing ->
      existing.title.equals(title, ignoreCase = true) && (now - existing.timestamp) < 15_000L
    }
    if (duplicate != null) {
      return mapOf(
        "status" to "SUCCESS",
        "done" to true,
        "voiceNoteId" to duplicate.id,
        "tripId" to targetTripId,
        "tripTitle" to (trip?.title ?: "Trip"),
        "title" to duplicate.title,
        "transcription" to duplicate.transcription,
        "message" to
          "Saved voice note '$title' to ${trip?.title ?: "trip"}. Task complete — do not call addVoiceNote again.",
      )
    }

    val dbEvents = eventDao.getEventsForTrip(targetTripId).first()
    val events =
      if (dbEvents.isNotEmpty()) {
        dbEvents
      } else {
        val seeded = DummyData.events.filter { it.tripId == targetTripId }
        if (seeded.isNotEmpty()) {
          eventDao.insertEvents(seeded)
        }
        seeded
      }

    val matchedEvent =
      if (!explicitEventId.isNullOrBlank()) {
        events.find { it.id == explicitEventId }
      } else {
        val combined = "$title $transcription".lowercase()
        events.find { ev ->
          (combined.contains("airport") ||
            combined.contains("flight") ||
            combined.contains("sim") ||
            combined.contains("baggage")) && ev.type == EventType.TRANSPORTATION ||
            (combined.contains("museum") ||
              combined.contains("barefoot") ||
              combined.contains("knees")) && ev.type == EventType.CULTURE ||
            combined.contains("hotel") && ev.type == EventType.ACCOMMODATION ||
            ev.title.lowercase().split(" ").any { word ->
              word.length > 3 && combined.contains(word)
            }
        }
      }

    val matchingJson =
      if (matchedEvent != null) {
        val escapedExtract = transcription.replace("\"", "\\\"")
        """[{"eventId":"${matchedEvent.id}","extract":"$escapedExtract"}]"""
      } else {
        "[]"
      }

    if (matchedEvent != null) {
      val updatedNotes = (matchedEvent.audioNotes + transcription).distinct()
      eventDao.insertEvent(matchedEvent.copy(audioNotes = updatedNotes))
    }

    val note =
      VoiceNoteEntity(
        id = UUID.randomUUID().toString(),
        tripId = targetTripId,
        title = title,
        transcription = transcription,
        timestamp = now,
        matchingEventsJson = matchingJson,
      )
    eventDao.insertVoiceNote(note)

    return mapOf(
      "status" to "SUCCESS",
      "done" to true,
      "voiceNoteId" to note.id,
      "tripId" to targetTripId,
      "tripTitle" to (trip?.title ?: "Trip"),
      "title" to title,
      "transcription" to transcription,
      "matchedEventId" to (matchedEvent?.id ?: ""),
      "matchedEventTitle" to (matchedEvent?.title ?: ""),
      "message" to
        "Saved voice note '$title' to ${trip?.title ?: "trip"}. Task complete — do not call addVoiceNote again.",
    )
  }
}

/** Tool to search for trips by destination, title, or ID. */
class SearchTripTool(private val tripDao: TripDao) :
  TravelDaoAgentTool(
    name = "searchTrip",
    description =
      "Searches for trips matching a title, destination location, or ID. Call this first when the user refers to a trip by city or name and you need its tripId.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "query" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional search keyword matching trip title or destination location.",
            ),
          "id" to FunctionSchema(type = FunctionType.STRING, description = "Optional trip ID."),
          "title" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional trip title keyword (e.g. 'Tokyo', 'Paris', 'Roman').",
            ),
          "location" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "Optional destination city or country (e.g. 'Tokyo', 'Paris', 'Rome').",
            ),
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val query = args["query"]?.toString()?.trim()
    val id = args["id"]?.toString()?.trim()
    val title = args["title"]?.toString()?.trim()
    val location = args["location"]?.toString()?.trim()

    val dbTrips = tripDao.getAllTrips().first()
    val allTrips = if (dbTrips.isNotEmpty()) dbTrips else DummyData.trips
    val matched = allTrips.filter { trip ->
      (query.isNullOrEmpty() ||
        trip.title.contains(query, ignoreCase = true) ||
        trip.location.contains(query, ignoreCase = true) ||
        trip.id.equals(query, ignoreCase = true)) &&
        (id.isNullOrEmpty() || trip.id.equals(id, ignoreCase = true)) &&
        (title.isNullOrEmpty() ||
          trip.title.contains(title, ignoreCase = true) ||
          trip.location.contains(title, ignoreCase = true)) &&
        (location.isNullOrEmpty() ||
          trip.location.contains(location, ignoreCase = true) ||
          trip.title.contains(location, ignoreCase = true))
    }

    return mapOf(
      "status" to "SUCCESS",
      "count" to matched.size,
      "trips" to
        matched.map {
          mapOf(
            "id" to it.id,
            "tripId" to it.id,
            "title" to it.title,
            "location" to it.location,
            "startDate" to it.startDate,
            "endDate" to it.endDate,
          )
        },
    )
  }
}

/** Tool to retrieve expenses for a trip from the Room database. */
class GetExpensesTool(
  private val expenseDao: ExpenseDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "getExpenses",
    description = "Retrieves all logged expenses for a specific trip.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The unique identifier of the trip (e.g. '2026-4').",
            )
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val tripId =
      args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
        ?: activeTripIdProvider()?.takeIf { it.isNotBlank() }
        ?: tripDao.getAllTrips().first().firstOrNull()?.id
        ?: "2026-4"
    val trip = tripDao.getTripById(tripId).first() ?: DummyData.trips.find { it.id == tripId }
    val tripCurrency = trip?.currency?.trim()?.uppercase()?.ifBlank { "USD" } ?: "USD"
    val totalBudget = trip?.budget ?: 2000.0
    val currencySymbol =
      when (tripCurrency) {
        "USD" -> "$"
        "EUR" -> "€"
        "GBP" -> "£"
        "JPY" -> "¥"
        "KRW" -> "₩"
        else -> "$tripCurrency "
      }
    fun usdRate(code: String): Double =
      when (code.trim().uppercase()) {
        "USD" -> 1.0
        "EUR" -> 1.08
        "GBP" -> 1.27
        "JPY" -> 0.0067
        "KRW" -> 0.00075
        else -> 1.0
      }

    val expenses = expenseDao.getExpensesForTrip(tripId).first()
    val tripUsdRate = usdRate(tripCurrency)
    val totalSpent =
      kotlin.math.round(
        expenses.sumOf {
          val expenseCurrency = it.currency.trim().uppercase()
          if (expenseCurrency == tripCurrency) {
            it.amount
          } else {
            (it.amount * usdRate(expenseCurrency)) / tripUsdRate
          }
        } * 100.0
      ) / 100.0
    val totalSpentUsd =
      kotlin.math.round(expenses.sumOf { it.amount * usdRate(it.currency) } * 100.0) / 100.0
    val remainingBudget = kotlin.math.round((totalBudget - totalSpent) * 100.0) / 100.0
    val remainingBudgetUsd =
      kotlin.math.round(((totalBudget * tripUsdRate) - totalSpentUsd) * 100.0) / 100.0
    val remainingBudgetJpy = kotlin.math.round(remainingBudgetUsd * 150.0)
    return mapOf(
      "tripId" to tripId,
      "currency" to tripCurrency,
      "count" to expenses.size,
      "totalSpent" to totalSpent,
      "totalBudget" to totalBudget,
      "remainingBudget" to remainingBudget,
      "totalSpentUsd" to totalSpentUsd,
      "totalBudgetUsd" to totalBudget * tripUsdRate,
      "remainingBudgetUsd" to remainingBudgetUsd,
      "remainingBudgetJpy" to remainingBudgetJpy,
      "expenses" to
        expenses.map {
          mapOf(
            "id" to it.id,
            "title" to it.title,
            "amount" to it.amount,
            "currency" to it.currency,
            "category" to it.category,
          )
        },
      "message" to
        "Found ${expenses.size} expenses totaling $currencySymbol$totalSpent $tripCurrency out of $currencySymbol$totalBudget $tripCurrency budget ($currencySymbol$remainingBudget $tripCurrency remaining).",
    )
  }
}

/** Tool to retrieve the itinerary events for a trip from the Room database. */
class GetItineraryTool(
  private val eventDao: EventDao,
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) :
  TravelDaoAgentTool(
    name = "getItinerary",
    description =
      "Retrieves the list of itinerary events (eventId, title, type, location) for a trip.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "tripId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description = "The unique identifier of the trip (e.g. '2026-4' for Tokyo).",
            )
        ),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val tripId =
      args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
        ?: activeTripIdProvider()?.takeIf { it.isNotBlank() }
        ?: tripDao.getAllTrips().first().firstOrNull()?.id
        ?: "2026-4"
    val dbEvents = eventDao.getEventsForTrip(tripId).first()
    val events =
      if (dbEvents.isNotEmpty()) {
        dbEvents
      } else {
        val fallback = DummyData.events.filter { it.tripId == tripId }
        if (fallback.isNotEmpty()) {
          eventDao.insertEvents(fallback)
        }
        fallback
      }
    return mapOf(
      "tripId" to tripId,
      "count" to events.size,
      "events" to
        events.map {
          mapOf(
            "eventId" to it.id,
            "title" to it.title,
            "type" to it.type.name,
            "location" to it.location,
          )
        },
      "message" to "Found ${events.size} events in itinerary for trip ($tripId).",
    )
  }
}

/**
 * Tool to retrieve rich subtype details (museum ticket price, hotel nightly rate, flight baggage
 * allowance, visitor tips) for a specific itinerary event by its `eventId`.
 */
class GetEventDetailsTool(
  private val eventDao: EventDao,
  private val tourDetailDao: TourDetailDao? = null,
) :
  TravelDaoAgentTool(
    name = "getEventDetails",
    description =
      "Retrieves details for an itinerary event by eventId (ticket price, hotel rate, baggage allowance, visitor tips).",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties =
        mapOf(
          "eventId" to
            FunctionSchema(
              type = FunctionType.STRING,
              description =
                "The unique identifier of the itinerary event (e.g. 'tok_3', 'tok_2', 'tok_1', 'par_3') returned by getItinerary.",
            )
        ),
      required = listOf("eventId"),
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val eventId = args["eventId"]?.toString()?.trim() ?: ""
    if (eventId.isEmpty()) {
      return mapOf("status" to "ERROR", "message" to "Missing eventId parameter.")
    }

    val event = eventDao.getEventById(eventId).first() ?: DummyData.events.find { it.id == eventId }
    val flight =
      eventDao.getFlightDetail(eventId).first()
        ?: DummyData.flightDetails.find { it.eventId == eventId }
    val hotel =
      eventDao.getHotelDetail(eventId).first()
        ?: DummyData.hotelDetails.find { it.eventId == eventId }
    val museum =
      eventDao.getMuseumDetail(eventId).first()
        ?: DummyData.museumDetails.find { it.eventId == eventId }
    val dining =
      eventDao.getDiningDetail(eventId).first()
        ?: DummyData.diningDetails.find { it.eventId == eventId }
    val tour =
      tourDetailDao?.getTourDetailByEventId(eventId)?.first()
        ?: DummyData.tourDetails.find { it.eventId == eventId }

    val title =
      event?.title
        ?: tour?.title
        ?: hotel?.name
        ?: dining?.restaurantName
        ?: flight?.let { "${it.airline} ${it.flightNum}" }
        ?: eventId
    val type = event?.type?.name ?: tour?.type ?: "ACTIVITY"
    val location =
      event?.location
        ?: museum?.address
        ?: hotel?.address
        ?: dining?.address
        ?: tour?.locationAddress
        ?: ""

    val result =
      mutableMapOf<String, Any>(
        "status" to "SUCCESS",
        "eventId" to eventId,
        "title" to title,
        "type" to type,
        "location" to location,
      )

    val summaryParts = mutableListOf<String>()
    if (museum != null) {
      if (museum.admissionPrice.isNotBlank()) {
        result["admissionPrice"] = museum.admissionPrice
        summaryParts.add("Admission ticket: ${museum.admissionPrice}")
      }
      if (museum.openingHours.isNotBlank()) {
        result["openingHours"] = museum.openingHours
        summaryParts.add("Hours: ${museum.openingHours}")
      }
    }
    if (hotel != null) {
      result["hotelName"] = hotel.name
      val rate = hotel.pricePerNight
      if (!rate.isNullOrBlank()) {
        result["pricePerNight"] = rate
        summaryParts.add("Rate: $rate")
      }
      val conf = hotel.confNumber
      if (!conf.isNullOrBlank()) {
        result["confirmationNumber"] = conf
      }
    }
    if (flight != null) {
      result["airline"] = flight.airline
      result["flightNumber"] = flight.flightNum
      val baggage = flight.baggageAllowance
      if (!baggage.isNullOrBlank()) {
        result["baggageAllowance"] = baggage
        summaryParts.add("Baggage: $baggage")
      }
    }
    if (dining != null) {
      result["restaurantName"] = dining.restaurantName
      result["partySize"] = dining.partySize
      val range = dining.priceRange
      if (!range.isNullOrBlank()) {
        result["priceRange"] = range
      }
    }
    if (tour != null) {
      result["tips"] = tour.notes
      if (tour.notes.isNotEmpty()) {
        summaryParts.add("Visitor tips: ${tour.notes.joinToString("; ")}")
      }
    }

    val summary =
      if (summaryParts.isNotEmpty()) {
        "$title — ${summaryParts.joinToString(" • ")}"
      } else {
        "$title ($location)"
      }
    result["summary"] = summary
    return result
  }
}


/** Tool to propose deleting a trip with a confirmation highlight. */
class ProposeDeleteTripTool(
  private val tripDao: TripDao,
  private val eventDao: EventDao,
  private val expenseDao: ExpenseDao?,
  private val activeTripIdProvider: () -> String? = { null },
) : TravelDaoAgentTool(
    name = "proposeDeleteTrip",
    description = "Proposes deleting an entire trip and all its associated events and expenses.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties = mapOf(
        "tripId" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The unique identifier of the trip to delete. Leave empty to use the active trip."
        ),
        "tripTitle" to FunctionSchema(
          type = FunctionType.STRING,
          description = "Optional title or keyword to find the trip if tripId is not known."
        )
      )
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val tripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
    val tripHint = args["tripTitle"]?.toString()
    val activeId = activeTripIdProvider()
    
    val allTrips = tripDao.getAllTrips().first()
    val trip = allTrips.find { dt ->
      (!tripId.isNullOrBlank() && dt.id == tripId) ||
      (!tripHint.isNullOrBlank() && (dt.id == tripHint || dt.location.contains(tripHint, ignoreCase = true) || dt.title.contains(tripHint, ignoreCase = true))) ||
      (!activeId.isNullOrBlank() && dt.id == activeId)
    } ?: (if (tripId.isNullOrBlank() && tripHint.isNullOrBlank()) allTrips.firstOrNull() else null)
    
    if (trip == null) {
      return mapOf("status" to "ERROR", "message" to "No trip found to delete.")
    }
    
    val events = eventDao.getEventsForTrip(trip.id).first()
    val expenses = expenseDao?.getExpensesForTrip(trip.id)?.first() ?: emptyList()
    
    return mapOf(
      "status" to "PENDING_CONFIRMATION",
      "tripId" to trip.id,
      "tripTitle" to trip.title,
      "eventCount" to events.size,
      "expenseCount" to expenses.size,
      "message" to "Are you sure you want to delete ${trip.title}? This will also delete ${events.size} events and ${expenses.size} expenses."
    )
  }
}

/** Tool to propose updating a trip with a confirmation highlight. */
class ProposeUpdateTripTool(
  private val tripDao: TripDao,
  private val activeTripIdProvider: () -> String? = { null },
) : TravelDaoAgentTool(
    name = "proposeUpdateTrip",
    description = "Proposes updating fields of an existing trip like title, budget, dates or participants. Computes proposed changes for confirmation.",
  ) {
  override val parametersSchema =
    FunctionSchema(
      type = FunctionType.OBJECT,
      properties = mapOf(
        "tripId" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The unique identifier of the trip to update."
        ),
        "tripTitleHint" to FunctionSchema(
          type = FunctionType.STRING,
          description = "Optional title or keyword to find the trip if tripId is not known."
        ),
        "newTitle" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The new title for the trip."
        ),
        "newBudget" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The new budget string for the trip."
        ),
        "newStartDate" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The new start date (YYYY-MM-DD)."
        ),
        "newEndDate" to FunctionSchema(
          type = FunctionType.STRING,
          description = "The new end date (YYYY-MM-DD)."
        ),
        "newParticipants" to FunctionSchema(
          type = FunctionType.STRING,
          description = "Comma separated list of new participants."
        )
      )
    )

  override suspend fun execute(args: Map<String, Any>): Map<String, Any> {
    val tripId = args["tripId"]?.toString()?.takeIf { it.isNotBlank() }
    val tripHint = args["tripTitleHint"]?.toString()
    val activeId = activeTripIdProvider()
    
    val allTrips = tripDao.getAllTrips().first()
    val trip = allTrips.find { dt ->
      (!tripId.isNullOrBlank() && dt.id == tripId) ||
      (!tripHint.isNullOrBlank() && (dt.id == tripHint || dt.location.contains(tripHint, ignoreCase = true) || dt.title.contains(tripHint, ignoreCase = true))) ||
      (!activeId.isNullOrBlank() && dt.id == activeId)
    } ?: (if (tripId.isNullOrBlank() && tripHint.isNullOrBlank()) allTrips.firstOrNull() else null)
    
    if (trip == null) {
      return mapOf("status" to "ERROR", "message" to "No trip found to update.")
    }
    
    val newTitle = args["newTitle"]?.toString()
    val newBudget = args["newBudget"]?.toString()
    val newStartDate = args["newStartDate"]?.toString()
    val newEndDate = args["newEndDate"]?.toString()
    val newParticipants = args["newParticipants"]?.toString()?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }
    
    val changes = mutableMapOf<String, Any>()
    
    
    var proposedTrip = trip
    if (!newTitle.isNullOrBlank() && newTitle != trip.title) {
       changes["title"] = mapOf("old" to trip.title, "new" to newTitle)
       proposedTrip = proposedTrip.copy(title = newTitle)
    }
    if (!newBudget.isNullOrBlank() && newBudget.toDoubleOrNull() != trip.budget) {
       changes["budget"] = mapOf("old" to trip.budget.toString(), "new" to newBudget)
       proposedTrip = proposedTrip.copy(budget = newBudget.toDoubleOrNull() ?: trip.budget)
    }
    if (!newStartDate.isNullOrBlank()) {
       val startTs = try { java.text.SimpleDateFormat("yyyy-MM-dd").parse(newStartDate)?.time ?: trip.startDate } catch (e: Exception) { trip.startDate }
       if (startTs != trip.startDate) {
          changes["startDate"] = mapOf("old" to trip.startDate.toString(), "new" to newStartDate)
          proposedTrip = proposedTrip.copy(startDate = startTs)
       }
    }
    if (!newEndDate.isNullOrBlank()) {
       val endTs = try { java.text.SimpleDateFormat("yyyy-MM-dd").parse(newEndDate)?.time ?: trip.endDate } catch (e: Exception) { trip.endDate }
       if (endTs != trip.endDate) {
          changes["endDate"] = mapOf("old" to trip.endDate.toString(), "new" to newEndDate)
          proposedTrip = proposedTrip.copy(endDate = endTs)
       }
    }
    if (newParticipants != null && newParticipants != trip.participants) {
       changes["participants"] = mapOf("old" to trip.participants.joinToString(", "), "new" to newParticipants.joinToString(", "))
       proposedTrip = proposedTrip.copy(participants = newParticipants)
    }

    
    return mapOf(
      "status" to "PENDING_CONFIRMATION",
      "tripId" to trip.id,
      "tripTitle" to trip.title,
      "changes" to changes,
      "proposedTrip" to proposedTrip,
      "message" to "Please review the proposed changes."
    )
  }
}

/** Aggregates Room-backed travel tools for injection into the Agent. */

class TravelDaoTools(
  val getFlightItinerary: GetFlightItineraryTool,
  val getTravelDocument: GetTravelDocumentTool,
  val checkDocumentValidity: CheckDocumentValidityTool,
  val readDocumentContent: ReadDocumentContentTool? = null,
  val addTravelDocument: AddTravelDocumentTool? = null,
  val addExpense: AddExpenseTool? = null,
  val addItineraryEvent: AddItineraryEventTool? = null,
  val addVoiceNote: AddVoiceNoteTool? = null,
  val searchTrip: SearchTripTool? = null,
  val getExpenses: GetExpensesTool? = null,
  val getItinerary: GetItineraryTool? = null,
  val getEventDetails: GetEventDetailsTool? = null,
  val proposeDeleteTrip: ProposeDeleteTripTool? = null,
  val proposeUpdateTrip: ProposeUpdateTripTool? = null,
) {
  constructor(
    eventDao: EventDao,
    tripDao: TripDao,
    travelDocumentDao: TravelDocumentDao,
    expenseDao: ExpenseDao? = null,
    travelDocumentManager: TravelDocumentManager? = null,
    documentSemanticSearch: DocumentSemanticSearch? = null,
    tourDetailDao: TourDetailDao? = null,
    activeTripIdProvider: () -> String? = { null },
  ) : this(
    getFlightItinerary = GetFlightItineraryTool(eventDao, tripDao, activeTripIdProvider),
    getTravelDocument = GetTravelDocumentTool(travelDocumentDao, documentSemanticSearch),
    checkDocumentValidity = CheckDocumentValidityTool(travelDocumentDao, tripDao),
    readDocumentContent =
      travelDocumentManager?.let {
        ReadDocumentContentTool(it, travelDocumentDao, documentSemanticSearch)
      },
    addTravelDocument =
      travelDocumentManager?.let { AddTravelDocumentTool(it, documentSemanticSearch) },
    addExpense = expenseDao?.let { AddExpenseTool(it, tripDao, activeTripIdProvider) },
    addItineraryEvent = AddItineraryEventTool(eventDao, tripDao, activeTripIdProvider),
    addVoiceNote = AddVoiceNoteTool(eventDao, tripDao, activeTripIdProvider),
    searchTrip = SearchTripTool(tripDao),
    getExpenses = expenseDao?.let { GetExpensesTool(it, tripDao, activeTripIdProvider) },
    getItinerary = GetItineraryTool(eventDao, tripDao, activeTripIdProvider),
    getEventDetails = GetEventDetailsTool(eventDao, tourDetailDao),
    proposeDeleteTrip = ProposeDeleteTripTool(tripDao, eventDao, expenseDao, activeTripIdProvider),
    proposeUpdateTrip = ProposeUpdateTripTool(tripDao, activeTripIdProvider),
  )

  fun asList(): List<TravelDaoAgentTool> = buildList {
    add(getFlightItinerary)
    add(getTravelDocument)
    add(checkDocumentValidity)
    addExpense?.let { add(it) }
    addItineraryEvent?.let { add(it) }
    addVoiceNote?.let { add(it) }
    searchTrip?.let { add(it) }
    getExpenses?.let { add(it) }
    getItinerary?.let { add(it) }
    getEventDetails?.let { add(it) }
    proposeDeleteTrip?.let { add(it) }
    proposeUpdateTrip?.let { add(it) }
  }
}
