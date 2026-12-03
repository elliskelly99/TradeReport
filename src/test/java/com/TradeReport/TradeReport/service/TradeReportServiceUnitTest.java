package com.TradeReport.TradeReport.service;

import com.TradeReport.TradeReport.DTO.CreateNewReport;
import com.TradeReport.TradeReport.DTO.ReportSortColumn;
import com.TradeReport.TradeReport.entities.TradeReport;
import com.TradeReport.TradeReport.entities.TradeReportStatus;
import com.TradeReport.TradeReport.entity.TradeReportRepository;
import com.TradeReport.TradeReport.exception.DuplicateTradeRefException;
import com.TradeReport.TradeReport.exception.ReportNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class TradeReportServiceUnitTest {

    @InjectMocks
    TradeReportService tradeReportService;
    @Mock
    TradeReportRepository tradeReportRepository;

    @Test
    public void getReportReturnTradeReport(){
        TradeReport tradeReport = new TradeReport(new BigDecimal("5.00"), "test", "test");

    when(tradeReportRepository.findById(1L)).thenReturn(Optional.of(tradeReport));

        TradeReport tradeReportCall = tradeReportService.getReport(1L);

        assert tradeReportCall.getFirm().equals(tradeReport.getFirm());

    }

    @Test
    public void createNewReportFailDueToDuplicateTradeRefAndFirm(){
        List<CreateNewReport> reports = List.of(
                new CreateNewReport(BigDecimal.ONE, "EAK Investment", "test1", "ELLIS"),
                new CreateNewReport(BigDecimal.ONE, "EAK Investment", "test1", "ELLIS"));

        Exception e = assertThrows(DuplicateTradeRefException.class, ()-> tradeReportService.createNewReportBulk(reports));

        assert(e.getMessage().contains("Duplicate trade reference"));
    }

    @Test
    public void uniqueKeyHasFirmFirstAndTradeRefSecond(){
        CreateNewReport.UniqueKey key =
                new CreateNewReport(BigDecimal.ONE, "FirmA", "REF-1", "ELLIS").uniqueKey();

        assertEquals("FirmA", key.firm());
        assertEquals("REF-1", key.tradeRefId());
    }

    @Test
    public void searchKeepsThePageSizeAndPageNumberInRange(){
        when(tradeReportRepository.search(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Page.empty());

        tradeReportService.searchReports(-3, 10_000, ReportSortColumn.amount, Sort.Direction.ASC, "", "", null); // too big, negative page
        tradeReportService.searchReports(2, 0, ReportSortColumn.id, Sort.Direction.DESC, "", "", null);          // too small

        verify(tradeReportRepository).search("", "", null, ReportSortColumn.amount, Sort.Direction.ASC, 0, 200);
        verify(tradeReportRepository).search("", "", null, ReportSortColumn.id, Sort.Direction.DESC, 2, 1);
    }

    @Test
    public void searchPassesTheUsersTextAndStatusStraightToTheRepository(){
        when(tradeReportRepository.search(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Page.empty());

        tradeReportService.searchReports(0, 50, ReportSortColumn.firm, Sort.Direction.DESC, " Ac_me% ", "ref", TradeReportStatus.OPEN);

        // The service does not touch the text: patterns and escaping are the repository's job.
        verify(tradeReportRepository).search(" Ac_me% ", "ref", TradeReportStatus.OPEN,
                ReportSortColumn.firm, Sort.Direction.DESC, 0, 50);
    }

    @Test
    public void auditHistoryForAMissingReportThrowsNotFound(){
        when(tradeReportRepository.existsById(99L)).thenReturn(false);

        assertThrows(ReportNotFoundException.class,
                () -> tradeReportService.getReportAuditHistoryByReportId(99L));
    }


}
