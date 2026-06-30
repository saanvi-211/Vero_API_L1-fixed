package com.vero.api;

/**
 * TransactionCandidateTest.java
 *
 * TransactionServiceTest already covers the service layer in isolation (Mockito
 * mocks around the repository): getAll/getById/getByAccount, createTransaction,
 * and the calculateMonthlySpend boundary logic.
 *
 * This file covers what that suite does NOT:
 *   1. BudgetCalculator — a plain static utility, previously unimplemented.
 *      No Spring context needed; these are pure unit tests.
 *   2. getTransactionsByDateRange — previously unimplemented, untested anywhere.
 *   3. Controller-level behaviour via MockMvc — things a service-level test
 *      cannot see at all: whether the response DTO actually contains the
 *      fields a client needs, whether @RequestParam validation produces a
 *      clean 400 instead of a 500, and the real JSON shape going over the wire.
 */

import com.vero.api.controller.TransactionController;
import com.vero.api.dto.TransactionRequest;
import com.vero.api.model.Category;
import com.vero.api.model.Transaction;
import com.vero.api.repository.TransactionRepository;
import com.vero.api.service.TransactionService;
import com.vero.api.service.TransactionServiceImpl;
import com.vero.api.util.BudgetCalculator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TransactionController.class)
class TransactionCandidateTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private TransactionService service;

    // ---------------------------------------------------------------
    // BudgetCalculator — plain unit tests, no Spring involved.
    // ---------------------------------------------------------------

    @Test
    void getTopSpendingCategories_returnsCategoriesSortedDescendingBySpend() {
        List<Transaction> transactions = List.of(
                Transaction.builder().category(Category.FOOD).amount(new BigDecimal("50.00")).build(),
                Transaction.builder().category(Category.FOOD).amount(new BigDecimal("50.00")).build(),
                Transaction.builder().category(Category.UTILITIES).amount(new BigDecimal("80.00")).build(),
                Transaction.builder().category(Category.TRANSPORT).amount(new BigDecimal("10.00")).build()
        );

        Map<Category, BigDecimal> result = BudgetCalculator.getTopSpendingCategories(transactions, 2);

        // FOOD totals 100.00 across two transactions, UTILITIES is a single 80.00 entry.
        // FOOD should rank first despite neither single transaction being the largest.
        assertThat(result).hasSize(2);
        assertThat(result.keySet()).containsExactly(Category.FOOD, Category.UTILITIES);
        assertThat(result.get(Category.FOOD)).isEqualByComparingTo("100.00");
    }

    @Test
    void getTopSpendingCategories_withEmptyList_returnsEmptyMap() {
        Map<Category, BigDecimal> result = BudgetCalculator.getTopSpendingCategories(List.of(), 3);

        assertThat(result).isEmpty();
    }

    @Test
    void getTopSpendingCategories_withTopNGreaterThanCategoryCount_returnsAllCategories() {
        List<Transaction> transactions = List.of(
                Transaction.builder().category(Category.FOOD).amount(new BigDecimal("20.00")).build(),
                Transaction.builder().category(Category.TRANSPORT).amount(new BigDecimal("10.00")).build()
        );

        Map<Category, BigDecimal> result = BudgetCalculator.getTopSpendingCategories(transactions, 10);

        assertThat(result).hasSize(2);
    }

    @Test
    void getTopSpendingCategories_withZeroTopN_returnsEmptyMap() {
        List<Transaction> transactions = List.of(
                Transaction.builder().category(Category.FOOD).amount(new BigDecimal("20.00")).build()
        );

        Map<Category, BigDecimal> result = BudgetCalculator.getTopSpendingCategories(transactions, 0);

        assertThat(result).isEmpty();
    }

    // ---------------------------------------------------------------
    // getTransactionsByDateRange — previously unimplemented, no endpoint
    // exposes it, so it needs direct service-level coverage.
    // ---------------------------------------------------------------

    @Test
    void getTransactionsByDateRange_includesBothEndpointsInclusive() {
        TransactionRepository repository = mock(TransactionRepository.class);
        TransactionServiceImpl serviceImpl = new TransactionServiceImpl(repository);

        LocalDate start = LocalDate.of(2024, 12, 1);
        LocalDate end = LocalDate.of(2024, 12, 31);
        Transaction onStartDate = Transaction.builder()
                .category(Category.FOOD).amount(BigDecimal.TEN).transactionDate(start).build();
        Transaction onEndDate = Transaction.builder()
                .category(Category.FOOD).amount(BigDecimal.TEN).transactionDate(end).build();

        when(repository.findByTransactionDateBetween(start, end))
                .thenReturn(List.of(onStartDate, onEndDate));

        List<Transaction> result = serviceImpl.getTransactionsByDateRange(start, end);

        assertThat(result).hasSize(2).containsExactly(onStartDate, onEndDate);
    }

    // ---------------------------------------------------------------
    // Controller-level tests via MockMvc.
    // ---------------------------------------------------------------

    @Test
    void postTransaction_returnsFullResponseShape_notBareEntity() throws Exception {
        // Regression test for the DTO-leak bug: the response body must contain
        // accountId and category, which the original TransactionResponse silently
        // dropped, and must not be the raw entity.
        TransactionRequest request = TransactionRequest.builder()
                .accountId(1L)
                .amount(new BigDecimal("19.99"))
                .description("Spotify Premium")
                .category(Category.ENTERTAINMENT)
                .transactionDate(LocalDate.of(2024, 12, 15))
                .build();

        Transaction saved = Transaction.builder()
                .id(42L)
                .accountId(1L)
                .amount(new BigDecimal("19.99"))
                .description("Spotify Premium")
                .category(Category.ENTERTAINMENT)
                .transactionDate(LocalDate.of(2024, 12, 15))
                .build();

        when(service.createTransaction(any(TransactionRequest.class))).thenReturn(saved);

        mockMvc.perform(post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(42))
                .andExpect(jsonPath("$.accountId").value(1))
                .andExpect(jsonPath("$.category").value("ENTERTAINMENT"))
                .andExpect(jsonPath("$.amount").value(19.99));
    }

    @Test
    void postTransaction_withMissingDescription_returns400() throws Exception {
        TransactionRequest invalidRequest = TransactionRequest.builder()
                .accountId(1L)
                .amount(new BigDecimal("19.99"))
                .category(Category.ENTERTAINMENT)
                .transactionDate(LocalDate.of(2024, 12, 15))
                .build();

        mockMvc.perform(post("/api/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void getMonthlySpend_withInvalidMonth_returns400NotInternalServerError() throws Exception {
        // Before adding @Min/@Max validation, month=13 reached LocalDate.of()
        // inside the service and threw an uncaught DateTimeException, which
        // Spring's default handling turns into a 500 — a client input error
        // masquerading as a server error.
        mockMvc.perform(get("/api/transactions/monthly-spend")
                        .param("year", "2024")
                        .param("month", "13"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void getMonthlySpend_withValidParams_returns200() throws Exception {
        when(service.calculateMonthlySpend(2024, 12))
                .thenReturn(Map.of(Category.FOOD, new BigDecimal("144.23")));

        mockMvc.perform(get("/api/transactions/monthly-spend")
                        .param("year", "2024")
                        .param("month", "12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.FOOD").value(144.23));
    }

    @Test
    void deleteTransaction_returns204() throws Exception {
        mockMvc.perform(delete("/api/transactions/1"))
                .andExpect(status().isNoContent());
    }

    @Test
    void getTransactionById_whenNotFound_returns404() throws Exception {
        when(service.getTransactionById(999L)).thenReturn(java.util.Optional.empty());

        mockMvc.perform(get("/api/transactions/999"))
                .andExpect(status().isNotFound());
    }
}
