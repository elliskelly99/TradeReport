package com.TradeReport.TradeReport.entity;


import com.TradeReport.TradeReport.DTO.FirmTotal;
import com.TradeReport.TradeReport.DTO.ReportSortColumn;
import com.TradeReport.TradeReport.DTO.StatusCount;
import com.TradeReport.TradeReport.entities.TradeReport;
import com.TradeReport.TradeReport.entities.TradeReportStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.JpaSort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Besides the usual CRUD, this repository answers the dashboard's search.
 *
 * How a search is built lives here, next to the queries it has to match:
 *  - the three public search methods (search, countByStatus, topFirmTotals) take plain user input;
 *  - they turn it into the lower-case, escaped LIKE patterns the @Query methods expect (escape character '!'),
 *    and into the sort the queries understand (including the alias "r" used in the queries below);
 *  - "no filter" is passed as the pattern "%" and every status, never as null, because Postgres cannot work out
 *    the type of a null inside lower().
 */
@Repository
public interface TradeReportRepository extends
        JpaRepository<TradeReport,Long> {

   boolean existsByTradeRefIdAndFirm(String refId, String firm);

   // Public search methods: plain input in, query out
   /**=
    * One page of reports. firmText and tradeRefText match anywhere in the text, ignoring case; status is optional
    * (null means every status). Ties are broken by id, so a page never repeats or skips a row.
    */
   default Page<TradeReport> search(String firmText, String tradeRefText, TradeReportStatus status,
                                    ReportSortColumn column, Sort.Direction direction, int page, int size) {
      return findMatching(likePattern(firmText), likePattern(tradeRefText), statusesFor(status),
              PageRequest.of(page, size, sortFor(column, direction)));
   }

   /** Reports per status. The status filter is not applied, so every status can show its count. */
   default List<StatusCount> countByStatus(String firmText, String tradeRefText) {
      List<StatusCount> counts = new ArrayList<>();

      for (Object[] row : countStatusesMatching(likePattern(firmText), likePattern(tradeRefText))) {
         TradeReportStatus status = (TradeReportStatus) row[0];
         Long count = (Long) row[1];
         counts.add(new StatusCount(status, count));
      }

      return counts;
   }

   /** The firms with the biggest total amount first, at most limit of them. */
   default List<FirmTotal> topFirmTotals(String firmText, String tradeRefText, TradeReportStatus status, int limit) {
      List<FirmTotal> totals = new ArrayList<>();

      List<Object[]> rows = sumByFirmMatching(likePattern(firmText), likePattern(tradeRefText), statusesFor(status),
              PageRequest.of(0, limit));
      for (Object[] row : rows) {
         String firm = (String) row[0];
         BigDecimal total = (BigDecimal) row[1];
         totals.add(new FirmTotal(firm, total));
      }

      return totals;
   }

   // ---------------------------------------------------------------------------------------------
   // The queries. They take ready-made patterns and return plain columns (status, count / firm, total);
   // the methods above turn those rows into StatusCount and FirmTotal. Use the methods above, not these.
   // ---------------------------------------------------------------------------------------------

   @Query("""
           select r from TradeReport r
           where lower(r.firm) like :firm escape '!'
             and lower(r.tradeRefId) like :tradeRef escape '!'
             and r.tradeReportStatus in :statuses
           """)
   Page<TradeReport> findMatching(@Param("firm") String firm,
                                  @Param("tradeRef") String tradeRef,
                                  @Param("statuses") Collection<TradeReportStatus> statuses,
                                  Pageable pageable);

   @Query("""
           select r.tradeReportStatus, count(r)
           from TradeReport r
           where lower(r.firm) like :firm escape '!'
             and lower(r.tradeRefId) like :tradeRef escape '!'
           group by r.tradeReportStatus
           """)
   List<Object[]> countStatusesMatching(@Param("firm") String firm, @Param("tradeRef") String tradeRef);

   /** The pageable only limits how many rows come back. */
   @Query("""
           select r.firm, sum(r.amount)
           from TradeReport r
           where lower(r.firm) like :firm escape '!'
             and lower(r.tradeRefId) like :tradeRef escape '!'
             and r.tradeReportStatus in :statuses
           group by r.firm
           order by sum(r.amount) desc
           """)
   List<Object[]> sumByFirmMatching(@Param("firm") String firm,
                                    @Param("tradeRef") String tradeRef,
                                    @Param("statuses") Collection<TradeReportStatus> statuses,
                                    Pageable pageable);

    //Helpers: keep these in step with the queries above


   // "%text%" in lower case, with LIKE wildcards in the text made literal (escape character '!').
   private static String likePattern(String text) {
      String clean;
      if (text == null) {
         clean = "";
      } else {
         clean = text.trim().toLowerCase();
      }

      clean = clean.replace("!", "!!");   // escape the escape character first
      clean = clean.replace("%", "!%");
      clean = clean.replace("_", "!_");

      return "%" + clean + "%";
   }

   private static List<TradeReportStatus> statusesFor(TradeReportStatus status) {
      if (status == null) {
         return List.of(TradeReportStatus.values());   // no filter: every status
      } else {
         return List.of(status);
      }
   }

   // "r" is the alias in findMatching. lastChange is the update time, or the create time if never updated.
   // firm and tradeRefId sort ignoring case: Postgres would otherwise put every lowercase name after every
   // uppercase one, so "firm6" would come after "TEST".
   private static Sort sortFor(ReportSortColumn column, Sort.Direction direction) {
      Sort primary;
      if (column == ReportSortColumn.lastChange) {
         primary = JpaSort.unsafe(direction, "coalesce(r.updatedOn, r.createdOn)");
      } else if (column == ReportSortColumn.firm) {
         primary = JpaSort.unsafe(direction, "lower(r.firm)");
      } else if (column == ReportSortColumn.tradeRefId) {
         primary = JpaSort.unsafe(direction, "lower(r.tradeRefId)");
      } else {
         primary = Sort.by(direction, column.name());
      }

      return primary.and(Sort.by(direction, "id"));   // id breaks ties so pages never repeat or skip a row
   }

}
