package com.TradeReport.TradeReport.entity;

import com.TradeReport.TradeReport.DTO.ReportSortColumn;
import com.TradeReport.TradeReport.entities.TradeReport;
import com.TradeReport.TradeReport.entities.TradeReportStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * The search methods on the repository build the LIKE patterns, the status list and the sort, then call the
 * @Query methods. This runs the real default methods against a stand-in for the queries, so no database is needed.
 * (The queries themselves are checked against real Postgres in TradeReportPostgresTest.)
 */
class TradeReportRepositoryTest {

    private TradeReportRepository repository() {
        TradeReportRepository repository = mock(TradeReportRepository.class, CALLS_REAL_METHODS);
        doReturn(Page.<TradeReport>empty()).when(repository).findMatching(anyString(), anyString(), any(), any());
        return repository;
    }

    @Test
    void textIsLowerCasedTrimmedAndWildcardsAreEscaped() {
        TradeReportRepository repository = repository();

        repository.search(" Ac_me% ", null, TradeReportStatus.OPEN, ReportSortColumn.id, Sort.Direction.DESC, 0, 50);

        ArgumentCaptor<String> firm = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> tradeRef = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<TradeReportStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        verify(repository).findMatching(firm.capture(), tradeRef.capture(), statuses.capture(), any(Pageable.class));

        assertEquals("%ac!_me!%%", firm.getValue());   // _ and % are literal, wrapped in %...%
        assertEquals("%%", tradeRef.getValue());       // null text means no filter
        assertEquals(List.of(TradeReportStatus.OPEN), List.copyOf(statuses.getValue()));
    }

    @Test
    void noStatusMeansEveryStatus() {
        TradeReportRepository repository = repository();

        repository.search("", "", null, ReportSortColumn.id, Sort.Direction.DESC, 0, 50);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<TradeReportStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        verify(repository).findMatching(anyString(), anyString(), statuses.capture(), any(Pageable.class));
        assertEquals(List.of(TradeReportStatus.values()), List.copyOf(statuses.getValue()));
    }

    @Test
    void sortBreaksTiesById() {
        TradeReportRepository repository = repository();

        repository.search("", "", null, ReportSortColumn.amount, Sort.Direction.ASC, 3, 25);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findMatching(anyString(), anyString(), any(), page.capture());
        assertEquals(3, page.getValue().getPageNumber());
        assertEquals(25, page.getValue().getPageSize());
        assertEquals(Sort.Direction.ASC, page.getValue().getSort().getOrderFor("amount").getDirection());
        assertEquals(Sort.Direction.ASC, page.getValue().getSort().getOrderFor("id").getDirection());
    }
}
