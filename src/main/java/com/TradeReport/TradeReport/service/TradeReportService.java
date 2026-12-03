package com.TradeReport.TradeReport.service;

import com.TradeReport.TradeReport.DTO.CreateNewReport;
import com.TradeReport.TradeReport.DTO.CreateNewReportResponse;
import com.TradeReport.TradeReport.DTO.FirmTotal;
import com.TradeReport.TradeReport.DTO.ReportPage;
import com.TradeReport.TradeReport.DTO.ReportSortColumn;
import com.TradeReport.TradeReport.DTO.ReportSummary;
import com.TradeReport.TradeReport.DTO.StatusCount;
import com.TradeReport.TradeReport.DTO.UpdateAmount;
import com.TradeReport.TradeReport.DTO.UpdateResponse;
import com.TradeReport.TradeReport.entities.TradeReport;
import com.TradeReport.TradeReport.entities.TradeReportStatus;
import com.TradeReport.TradeReport.entities.TradeReportsAudits;
import com.TradeReport.TradeReport.event.TradeReportEvent;
import com.TradeReport.TradeReport.exception.DuplicateTradeRefException;
import com.TradeReport.TradeReport.exception.ReportAlreadyExistsException;
import com.TradeReport.TradeReport.exception.ReportNotFoundException;
import com.TradeReport.TradeReport.entities.OutboxEvent;
import com.TradeReport.TradeReport.entity.OutboxEventRepository;
import com.TradeReport.TradeReport.entity.TradeReportRepository;
import com.TradeReport.TradeReport.entity.TradeReportsAuditsRepository;
import com.TradeReport.TradeReport.exception.UpdateFailDuplicateAmountExistAlreadyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Service
public class TradeReportService {
    static final int MAX_LIST_SIZE = 200;
    static final int TOP_FIRMS = 6;

    @Autowired
    TradeReportRepository tradeReportRepository;

    @Autowired
    TradeReportsAuditsRepository tradeReportsAuditsRepository;

    @Autowired
    OutboxEventRepository outboxEventRepository;

    /*
        Report and its outbox row commit together;
        the relay publishes at least once delivery
        the event and the
        Kafka consumer writes the audit decoupling by event_id (idempotent feature).

     */
    @Transactional
    public CreateNewReportResponse createNewReport(CreateNewReport report){
    /*
        DESIGN CHOICE: STRICT CREATE
            - An existing (firm, tradeRefId) is refused with a 409. It is never returned or changed.
            - A failure inside this transaction rolls back the report and its outbox row together.

        TRADE-OFF: NO BUILT-IN RETRIES (FAIL FAST)
            Pros:
                - From a regulator's view, the user must always know which reports were created.
                  If the backend retried silently, a user who got a 500 and left the client could
                  have a report created behind their back.
                - The client sees a failure as soon as it happens.
            Cons:
                - failures reach the user, who must retry by hand.

        RESOLUTION:
            The client retries, and either the report is created or it gets a 409 saying
            it already exists, then reads the report to see what happened.

        CONCURRENCY: The early check gives a clear error. The unique constraint on (firm, tradeRefId)
            still decides a race, and the loser also gets a 409.

    */

        if(tradeReportRepository.existsByTradeRefIdAndFirm(report.tradeRefId(), report.firm())){
            throw new ReportAlreadyExistsException(report.firm(), report.tradeRefId());
        }

        TradeReport mappedReport = new TradeReport(report.amount(), report.firm(), report.tradeRefId());

        TradeReport savedReport = tradeReportRepository.saveAndFlush(mappedReport);

        outboxEventRepository.save(new OutboxEvent(
                TradeReportEvent.of(savedReport, TradeReportStatus.OPEN, report.user())));

        return new CreateNewReportResponse(savedReport.getId(),savedReport.getAmount(), savedReport.getFirm(),savedReport.getTradeRefId(), savedReport.getCreatedOn(),
                savedReport.getTradeReportStatus());
    }

    //DESIGN DECISION: ATOMIC BULK UPLOAD SUCCEED OR FAIL TOGETHER
    @Transactional
    public List<CreateNewReportResponse> createNewReportBulk(List<CreateNewReport> requests){
        rejectDuplicatesWithinRequest(requests);
        List<TradeReport> saved = saveInKeyOrder(requests);   // comes back in request order
        saveOutboxEvents(saved, requests);
        return toResponses(saved);
    }

    //FAIL FAST DESIGN: CHECK THAT USER REQUEST HAS UNIQUE TRADE REF ID AND FIRM FOR EACH REPORT
    private void rejectDuplicatesWithinRequest(List<CreateNewReport> requests) {
        HashSet<CreateNewReport.UniqueKey> seenKeys = new HashSet<>();

        for (CreateNewReport request : requests) {
            if (!seenKeys.add(request.uniqueKey())) {
                throw new DuplicateTradeRefException(request.firm(), request.tradeRefId());
            }
        }
    }

    /*
        DEADLOCK PREVENTION: insert in a fixed key order (firm, then tradeRefId), not in request order.
        Each insert locks its key in the unique index until the transaction ends. Two overlapping batches
        that insert the same keys in opposite order would each wait for a key the other holds, and Postgres
        would abort one with "deadlock detected" (a 500). If every batch locks in the same order, the second
        batch just waits for the first to finish and then fails cleanly on the unique index (a 409).
        The returned list is put back in REQUEST order, so results and outbox events still line up with the request.
     */
    private List<TradeReport> saveInKeyOrder(List<CreateNewReport> requests) {
        // 1. Sort a COPY of the requests by firm, then trade reference.
        List<CreateNewReport> inKeyOrder = new ArrayList<>(requests);
        inKeyOrder.sort(Comparator.comparing(CreateNewReport::firm)//get request firm
                                  .thenComparing(CreateNewReport::tradeRefId));//get requests tradeRefId

        // 2. Save them in that order.
        List<TradeReport> toSave = new ArrayList<>();
        for (CreateNewReport request : inKeyOrder) {
            toSave.add(new TradeReport(request.amount(), request.firm(), request.tradeRefId()));
        }
        List<TradeReport> saved = tradeReportRepository.saveAllAndFlush(toSave);//SAFELY THROWS UNIQUE KEY CONSTRAINT INSTEAD OF DEADLOCKING

        // 3. Remember each saved report by its key (a key appears once per request, checked earlier).
        Map<CreateNewReport.UniqueKey, TradeReport> savedByKey = new HashMap<>();
        for (TradeReport report : saved) {
            savedByKey.put(new CreateNewReport.UniqueKey(report.getFirm(), report.getTradeRefId()), report);
        }

        // 4. Hand them back in the ORIGINAL request order.
        List<TradeReport> inRequestOrder = new ArrayList<>();
        for (CreateNewReport request : requests) {
            inRequestOrder.add(savedByKey.get(request.uniqueKey()));
        }
        return inRequestOrder;
    }
    //SAVED IN ORDER OF REQUEST MAPPED WITH THE USER OF THE REQUEST
    private void saveOutboxEvents(List<TradeReport> saved, List<CreateNewReport> requests) {
        List<OutboxEvent> outboxEvents = new ArrayList<>(saved.size());
        for (int i = 0; i < saved.size(); i++) {
            outboxEvents.add(new OutboxEvent(
                    TradeReportEvent.of(saved.get(i), TradeReportStatus.OPEN, requests.get(i).user())));
        }
        outboxEventRepository.saveAllAndFlush(outboxEvents);
    }

    private List<CreateNewReportResponse> toResponses(List<TradeReport> saved) {
        List<CreateNewReportResponse> responses = new ArrayList<>();
        for (TradeReport report : saved) {
            responses.add(new CreateNewReportResponse(report.getId(), report.getAmount(), report.getFirm(),
                    report.getTradeRefId(), report.getCreatedOn(), report.getTradeReportStatus()));
        }
        return responses;
    }


    /*
        Design choice:
            optimistic locking on report entity handles concurrency
            Trade off: No retry
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void cancelReport(Long Id, String user){
        TradeReport tradeReport = tradeReportRepository.findById(Id).orElseThrow(
                () -> new ReportNotFoundException(Id)
        );

        if(tradeReport.getTradeReportStatus().equals(TradeReportStatus.OPEN)){
            TradeReportsAudits tradeReportsAudits = new TradeReportsAudits(tradeReport, TradeReportStatus.CANCEL, user);
        }

        // TODO NOTE: cancelReport is still incomplete (pre-existing, out of scope): it saves nothing and is not exposed.
    }

    public TradeReport getReport(Long Id){
        return tradeReportRepository.findById(Id).orElseThrow(
                () -> new ReportNotFoundException(Id));
    }

    /** Audit rows for one report, oldest version first. 404 if the report does not exist. */
    public List<TradeReportsAudits> getReportAuditHistoryByReportId(Long Id){
        if (!tradeReportRepository.existsById(Id)) {
            throw new ReportNotFoundException(Id);
        }
        return tradeReportsAuditsRepository.findByTradeReportIdOrderByReportVersionAsc(Id);
    }

    /**
     * One page of reports. The policy lives here: the page size is kept between 1 and MAX_LIST_SIZE, so one call
     * cannot return the whole table, and page numbers start at 0. How the search itself is built (patterns, sort)
     * is the repository's job.
     */
    public ReportPage searchReports(int page, int size, ReportSortColumn sortBy, Sort.Direction direction,
                                    String firm, String tradeRef, TradeReportStatus status) {
        int pageSize = Math.max(1, Math.min(size, MAX_LIST_SIZE));
        int pageNumber = Math.max(0, page);

        Page<TradeReport> found = tradeReportRepository.search(
                firm, tradeRef, status, sortBy, direction, pageNumber, pageSize);

        return new ReportPage(found.getContent(), found.getNumber(), found.getSize(),
                found.getTotalElements(), found.getTotalPages());
    }

    /** Count per status (every status is present, zero when none) and the biggest firms, over all matching reports. */
    public ReportSummary summarize(String firm, String tradeRef, TradeReportStatus status) {
        Map<TradeReportStatus, Long> counts = new EnumMap<>(TradeReportStatus.class);
        for (TradeReportStatus s : TradeReportStatus.values()) {
            counts.put(s, 0L);
        }
        for (StatusCount row : tradeReportRepository.countByStatus(firm, tradeRef)) {
            counts.put(row.status(), row.count());
        }

        List<FirmTotal> firms = tradeReportRepository.topFirmTotals(firm, tradeRef, status, TOP_FIRMS);
        return new ReportSummary(counts, firms);
    }

    /*
     Design choice:
         optimistic locking on report entity handles concurrency
         Trade off: No retry
  */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UpdateResponse updateAmount(UpdateAmount updates){


            Long id = updates.reportId();
            BigDecimal amount = updates.amount();

            TradeReport tradeReport = tradeReportRepository.findById(id).orElseThrow(
                    () -> new ReportNotFoundException(id));

            // STALE CLIENT CHECK: the client edited an older version of this report, so reject (409)
            // instead of overwriting the newer change.
            if(!updates.version().equals(tradeReport.getVersion())){
                throw new ObjectOptimisticLockingFailureException(TradeReport.class, id);
            }

            //CHECK THAT THE AMOUNT IS DIFFERENT FROM THE CURRENT VERSION
            if(updates.amount().compareTo(tradeReport.getAmount()) == 0){
                throw new UpdateFailDuplicateAmountExistAlreadyException(tradeReport.getFirm(), tradeReport.getAmount());
            }

            tradeReport.setAmount(amount);
            tradeReport.setUpdatedOn(Instant.now());
            tradeReport.setStatus(TradeReportStatus.UPDATE);

            TradeReport updatedReport = tradeReportRepository.saveAndFlush(tradeReport);

            outboxEventRepository.save(new OutboxEvent(
                    TradeReportEvent.of(updatedReport, TradeReportStatus.UPDATE, updates.user())));

        return new UpdateResponse(updatedReport.getId(), updatedReport.getTradeRefId(), updatedReport.getFirm(),
                    updatedReport.getAmount(), updates.user(), updatedReport.getVersion());

    }

}
