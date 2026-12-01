package uk.gov.justice.digital.hmpps.hmppsauditapi.resource

import org.apache.avro.generic.GenericRecord
import org.apache.parquet.avro.AvroParquetReader
import org.apache.parquet.io.LocalInputFile
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import uk.gov.justice.digital.hmpps.hmppsauditapi.config.AthenaPropertiesFactory
import uk.gov.justice.digital.hmpps.hmppsauditapi.jpa.PrisonerAuditRepository
import uk.gov.justice.digital.hmpps.hmppsauditapi.jpa.StaffAuditRepository
import uk.gov.justice.digital.hmpps.hmppsauditapi.jpa.model.toAuditEvent
import uk.gov.justice.digital.hmpps.hmppsauditapi.listeners.model.AuditEvent
import uk.gov.justice.digital.hmpps.hmppsauditapi.listeners.model.AuditEventType
import uk.gov.justice.digital.hmpps.hmppsauditapi.services.AuditConsolidationService
import uk.gov.justice.digital.hmpps.hmppsauditapi.services.AuditQueueService
import uk.gov.justice.digital.hmpps.hmppsauditapi.services.AuditS3Client
import uk.gov.justice.digital.hmpps.hmppsauditapi.services.generateFilename
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random

@RestController
@Profile("aws-testing")
@RequestMapping("/internal/dev-testing/consolidation/{auditEventType}/test-runs")
@PreAuthorize("hasRole('ROLE_AUDIT_INTEGRATION_TEST')")
class DevTestingController(
  private val staffAuditRepository: StaffAuditRepository,
  private val prisonerAuditRepository: PrisonerAuditRepository,
  private val auditQueueService: AuditQueueService,
  private val auditConsolidationService: AuditConsolidationService,
  private val auditS3Client: AuditS3Client,
  private val athenaPropertiesFactory: AthenaPropertiesFactory,
) {

  enum class TestRunStatus { PENDING, PASSED, FAILED }

  data class TestRunStarted(val runId: UUID)

  data class TestRunResult(val status: TestRunStatus)

  /** Sends test events through the audit queue, waits for them to be saved, then starts consolidation for their date. */
  @PostMapping
  fun startTestRun(@PathVariable auditEventType: AuditEventType): ResponseEntity<TestRunStarted> {
    if (auditEventType !in SUPPORTED_TYPES) return ResponseEntity.badRequest().build()
    val runId = UUID.randomUUID()
    val date = testDateFor(runId)
    return withoutErrorDetails(auditEventType, runId) {
      createTestEvents(auditEventType, runId, date)
      auditConsolidationService.startConsolidationJob(auditEventType, date, TEST_KEY_PREFIX)
      log.info("Started {} consolidation test run {} for {}", auditEventType, runId, date)
      ResponseEntity.accepted().body(TestRunStarted(runId))
    }
  }

  @GetMapping("/{runId}")
  fun getTestRunStatus(
    @PathVariable auditEventType: AuditEventType,
    @PathVariable runId: UUID,
  ): ResponseEntity<TestRunResult> {
    if (auditEventType !in SUPPORTED_TYPES) return ResponseEntity.badRequest().build()
    return withoutErrorDetails(auditEventType, runId) {
      val expectedEvents = findTestRunEvents(auditEventType, runId, testDateFor(runId))
      if (expectedEvents.isEmpty()) {
        ResponseEntity.notFound().build()
      } else {
        ResponseEntity.ok(TestRunResult(checkConsolidatedFile(auditEventType, runId, expectedEvents)))
      }
    }
  }

  private fun <T : Any> withoutErrorDetails(auditEventType: AuditEventType, runId: UUID, block: () -> ResponseEntity<T>): ResponseEntity<T> = try {
    block()
  } catch (ex: Exception) {
    log.error("{} consolidation test run {} failed", auditEventType, runId, ex)
    ResponseEntity.status((ex as? ResponseStatusException)?.statusCode ?: HttpStatus.INTERNAL_SERVER_ERROR).build()
  }

  private fun checkConsolidatedFile(auditEventType: AuditEventType, runId: UUID, expectedEvents: List<AuditEvent>): TestRunStatus {
    val bucketName = athenaPropertiesFactory.getProperties(auditEventType).s3BucketName
    val key = generateFilename(auditEventType, testDateFor(runId), TEST_KEY_PREFIX)
    val file = Files.createTempFile("${auditEventType.name.lowercase()}-consolidation-test-", ".parquet")
    try {
      if (!auditS3Client.download(bucketName, key, file)) {
        log.info("{} consolidation test run {}: s3://{}/{} not found yet", auditEventType, runId, bucketName, key)
        return TestRunStatus.PENDING
      }
      val actualEvents = readAuditEvents(file, expectedEvents.mapNotNull { it.id }.toSet())
      // A file without any of this run's events is from an earlier run on the same date
      if (actualEvents.isEmpty()) {
        log.info("{} consolidation test run {}: s3://{}/{} does not contain the run's events yet", auditEventType, runId, bucketName, key)
        return TestRunStatus.PENDING
      }
      if (actualEvents != expectedEvents) {
        log.warn(
          "{} consolidation test run {} failed: s3://{}/{} does not contain the expected events. Expected {} but was {}",
          auditEventType,
          runId,
          bucketName,
          key,
          expectedEvents,
          actualEvents,
        )
        return TestRunStatus.FAILED
      }
      log.info("{} consolidation test run {} passed", auditEventType, runId)
      return TestRunStatus.PASSED
    } finally {
      Files.deleteIfExists(file)
    }
  }

  private fun createTestEvents(auditEventType: AuditEventType, runId: UUID, date: LocalDate) {
    val startOfDate = date.atStartOfDay().toInstant(ZoneOffset.UTC)
    // Distinct whole-millisecond times so the consolidated file order (when, id) is deterministic
    generateSequence { Random.nextLong(MILLIS_PER_DAY) }.distinct().take(NUMBER_OF_TEST_EVENTS).sorted()
      .mapIndexed { index, offset -> createTestEvent(startOfDate.plusMillis(offset), runId, index) }
      .forEach { sendTestEvent(auditEventType, it) }
    waitForTestEventsToBeSaved(auditEventType, runId, date)
  }

  private fun sendTestEvent(auditEventType: AuditEventType, event: AuditEvent) = when (auditEventType) {
    AuditEventType.STAFF -> auditQueueService.sendAuditEvent(event)
    AuditEventType.PRISONER -> auditQueueService.sendPrisonerAuditEvent(event)
    else -> throw IllegalArgumentException("Unsupported audit event type $auditEventType")
  }

  // Events are saved asynchronously by the queue listener, so wait for all of them before consolidation is triggered
  private fun waitForTestEventsToBeSaved(auditEventType: AuditEventType, runId: UUID, date: LocalDate) {
    val deadline = Instant.now().plus(SAVE_TIMEOUT)
    var savedEvents = findTestRunEvents(auditEventType, runId, date)
    while (savedEvents.size < NUMBER_OF_TEST_EVENTS && Instant.now().isBefore(deadline)) {
      Thread.sleep(SAVE_POLL_INTERVAL)
      savedEvents = findTestRunEvents(auditEventType, runId, date)
    }
    if (savedEvents.size < NUMBER_OF_TEST_EVENTS) {
      throw IllegalStateException("Only ${savedEvents.size} of $NUMBER_OF_TEST_EVENTS test events were saved within $SAVE_TIMEOUT")
    }
  }

  private fun findTestRunEvents(auditEventType: AuditEventType, runId: UUID, date: LocalDate): List<AuditEvent> {
    val start = date.atStartOfDay().toInstant(ZoneOffset.UTC)
    val end = start.plusMillis(MILLIS_PER_DAY)
    return when (auditEventType) {
      AuditEventType.STAFF ->
        staffAuditRepository
          .findAllByWhatAndCorrelationIdAndWhenGreaterThanEqualAndWhenLessThanOrderByWhenAscIdAsc(TEST_EVENT_WHAT, runId.toString(), start, end)
          .map { it.toAuditEvent() }
      AuditEventType.PRISONER ->
        prisonerAuditRepository
          .findAllByWhatAndCorrelationIdAndWhenGreaterThanEqualAndWhenLessThanOrderByWhenAscIdAsc(TEST_EVENT_WHAT, runId.toString(), start, end)
          .map { it.toAuditEvent() }
      else -> throw IllegalArgumentException("Unsupported audit event type $auditEventType")
    }
  }

  private fun createTestEvent(time: Instant, runId: UUID, index: Int) = AuditEvent(
    what = TEST_EVENT_WHAT,
    `when` = time,
    operationId = UUID.randomUUID().toString(),
    subjectId = "subject-$index",
    subjectType = "CONSOLIDATION_TEST",
    correlationId = runId.toString(),
    who = TEST_EVENT_WHO,
    service = "hmpps-audit-api",
    details = "{\"index\": $index}",
  )

  // Streams the file so only this run's events are held in memory, however many other events the day has
  private fun readAuditEvents(file: Path, ids: Set<UUID>): List<AuditEvent> = AvroParquetReader.builder<GenericRecord>(LocalInputFile(file)).build().use { reader ->
    generateSequence { reader.read() }
      .filter { UUID.fromString(it.get("id").toString()) in ids }
      .map { it.toAuditEvent() }
      .toList()
  }

  private fun GenericRecord.toAuditEvent() = AuditEvent(
    id = UUID.fromString(get("id").toString()),
    what = get("what").toString(),
    `when` = Instant.parse(get("when").toString()),
    operationId = get("operationId")?.toString(),
    subjectId = get("subjectId")?.toString(),
    subjectType = get("subjectType").toString(),
    correlationId = get("correlationId")?.toString(),
    who = get("who")?.toString(),
    service = get("service")?.toString(),
    details = get("details")?.toString(),
  )

  private companion object {
    val log: Logger = LoggerFactory.getLogger(DevTestingController::class.java)
    val SUPPORTED_TYPES = setOf(AuditEventType.STAFF, AuditEventType.PRISONER)
    const val NUMBER_OF_TEST_EVENTS = 5
    val SAVE_TIMEOUT: Duration = Duration.ofSeconds(15)
    val SAVE_POLL_INTERVAL: Duration = Duration.ofMillis(300)
    const val TEST_EVENT_WHAT = "CONSOLIDATION_INTEGRATION_TEST"
    const val TEST_EVENT_WHO = "CONSOLIDATION_TEST"

    // The audit bucket is in governance mode, so test files can't be deleted; keep them out of the real folders
    const val TEST_KEY_PREFIX = "integration-tests/"
    const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

    // Before any real audit data, so consolidating a test date never reads or copies real events
    val TEST_DATE_RANGE_START: LocalDate = LocalDate.of(1900, 1, 1)
    val TEST_DATE_RANGE_END_EXCLUSIVE: LocalDate = LocalDate.of(1970, 1, 1)
    val TEST_DATE_RANGE_DAYS: Long = ChronoUnit.DAYS.between(TEST_DATE_RANGE_START, TEST_DATE_RANGE_END_EXCLUSIVE)

    // Derived from the run ID so callers never supply a date
    fun testDateFor(runId: UUID): LocalDate = TEST_DATE_RANGE_START.plusDays(Math.floorMod(runId.leastSignificantBits, TEST_DATE_RANGE_DAYS))
  }
}
