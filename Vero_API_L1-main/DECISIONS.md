# Decisions

**Name:** [YOUR NAME]

**Date started:** [DATE]

**Date submitted:** [DATE]

I started by reading `BUSINESS_CONTEXT.md` and `README.md` to understand what "good" meant
here, then read every source file end to end before changing anything, tracing each
endpoint from controller to repository. I prioritised the monthly-spend bug first since
it's the visible piece blocking the demo, then the two `TODO` stubs (`BudgetCalculator`,
`getTransactionsByDateRange`) since they're part of the public contract and have existing
tests written against them, then the DTO/entity-leak issue, then the `Auditable` decision,
and finally validation/error handling once the core behaviour was correct.

---

## 1. Code & Design Decisions

**The codebase includes an `Auditable` abstract class that is not currently used by any
entity. What did you do with it, if anything?**

I extended both `Transaction` and `Account` from `Auditable`. The pattern is a
`@MappedSuperclass`: JPA flattens the parent's fields (`createdAt`, `updatedAt`) directly
into each subclass's table at schema-generation time rather than creating a separate
joined table, so there's no extra join cost at query time. The tradeoff is that you can't
polymorphically query "all auditable entities" the way you could with a real
`@Entity`/`@Inheritance` hierarchy — but we don't need that here. Given that the team is
about to build three more features on this foundation (per `BUSINESS_CONTEXT.md`), and
every new entity will plausibly want creation/update tracking, wiring it up now costs two
lines per entity and removes the temptation for someone to hand-roll `createdAt` logic
inconsistently later. Leaving it unused was strictly worse than using it: dead, correctly-
written code in a codebase is a trap — it looks like it should already be wired up, and a
future engineer might assume it is.

**`TransactionResponse` is used as the outbound DTO for the API. What changes did you
make to it, if any?**

The original DTO only included `id`, `amount`, `description`, and `transactionDate` — it
silently dropped `accountId` and `category`, both of which a real client needs (you can't
build an "all transactions for this account" view or a category filter UI without them).
I added both fields. A response DTO matters because it's the contract boundary: the
entity is free to change shape (gain audit columns, gain a `@ManyToOne Account`
relationship, gain internal-only fields) without silently changing what's exposed to
clients, and without risking a lazy-loading exception or an accidental data leak if a
sensitive field gets added to the entity later. Returning an entity directly couples your
public API to your persistence model — exactly the bug I fixed in `createTransaction`,
which returned `ResponseEntity<Transaction>` while every other endpoint used the DTO.

**The `BudgetCalculator` requires grouping and sorting data. What approach did you
choose?**

I used `Collectors.groupingBy(Transaction::getCategory, Collectors.reducing(...))` to
produce a `Map<Category, BigDecimal>` of totals, then turned `entrySet()` into a stream,
sorted by `Map.Entry.comparingByValue().reversed()`, applied `limit(topN)`, and collected
into a `LinkedHashMap` (which preserves insertion order, so the sorted order survives into
the returned map — a plain `HashMap` would not guarantee that). I considered a
`PriorityQueue`/heap-based top-K approach, which would be more efficient for very large
category counts and small `topN` (O(n log k) instead of O(n log n)), but with at most 7
categories (the `Category` enum), sorting the whole thing is simpler, more readable, and
the performance difference is meaningless at this scale. I'd reach for the heap approach
if this were ranking thousands of distinct keys.

**Were there any decisions you made that are not covered by the questions above?**

The most significant one: `TransactionServiceImpl` had a method,
`getCategoryTransactionsForMonth`, that called `repository.findByCategoryAndMonth(...)` —
a method that does not exist anywhere on `TransactionRepository`. This doesn't compile.
The method isn't declared on the `TransactionService` interface, isn't called by the
controller, and has no test. I deleted it rather than implementing the missing repository
query, because nothing in the documented API surface needs it, and adding a query method
purely to make dead code compile would be solving the wrong problem. If a future feature
needs "transactions in category X during month Y", I'd add it properly at that point,
backed by a test and an actual caller.

---

## 2. Bug Fixes & Issues Found

1. **Off-by-one in `calculateMonthlySpend` (the demo-blocking bug).** The filter used
   `t.getTransactionDate().isAfter(startOfMonth)`, which excludes the 1st of the month —
   any transaction dated exactly on day 1 was silently dropped from the report. I found
   it by reading the existing (failing) test `testCalculateMonthlySpend_includesFirstDayOfMonth`
   in `TransactionServiceTest`, which documents the exact expected behaviour. Fixed by
   changing the condition to `!isBefore(startOfMonth)`.

2. **`BudgetCalculator.getTopSpendingCategories` was an unimplemented stub** returning an
   empty map unconditionally. Two existing tests in `TransactionServiceTest` were failing
   against it. Implemented as described above.

3. **`getTransactionsByDateRange` was an unimplemented stub** returning
   `Collections.emptyList()` unconditionally, despite being part of the `TransactionService`
   interface contract. Added a derived query, `findByTransactionDateBetween`, to the
   repository (Spring Data's `Between` compiles to a SQL `BETWEEN`, which is inclusive on
   both ends — matching the interface's documented contract) and delegated to it.

4. **`getCategoryTransactionsForMonth` did not compile** — see above; removed.

5. **`POST /api/transactions` leaked the `Transaction` entity** instead of returning
   `TransactionResponse` like every other endpoint. Fixed.

6. **`monthly-spend` had no input validation.** Passing `month=13` reached
   `LocalDate.of(year, month, 1)` inside the service and threw an uncaught
   `DateTimeException`, which Spring's default error handling turns into an opaque 500 —
   a client input error reported as a server failure. Added `@Min(1) @Max(12)` on the
   `month` parameter, `@Validated` on the controller, and a `GlobalExceptionHandler` that
   maps the resulting `ConstraintViolationException` (and `MethodArgumentNotValidException`
   from `@Valid` request bodies) to a clean 400.

**Were there any problems you noticed but chose not to fix?**

`TransactionRepository.findByCategory` is declared but never called anywhere in the
codebase. I left it — it's harmless, doesn't fail to compile, and a future
category-filter endpoint would likely want it. Removing unused-but-correct repository
methods felt like scope creep relative to fixing things that are actually broken.

---

## 3. Testing Decisions

`TransactionCandidateTest.java` covers three things `TransactionServiceTest` does not:

- **`BudgetCalculator` as a pure unit** — empty input, `topN` of zero, `topN` larger than
  the number of distinct categories, and a case where the category with the most total
  spend is not the category with the single largest transaction (to actually exercise the
  grouping-then-summing logic, not just the sort).
- **`getTransactionsByDateRange`** — directly against `TransactionServiceImpl`, since no
  controller endpoint exposes it and it had zero coverage anywhere.
- **Controller-level behaviour via `MockMvc`** — whether the JSON actually returned to a
  client contains `accountId`/`category` (the DTO bug), whether invalid `month` produces a
  400 and not a 500, whether a missing required field on the request body produces a 400,
  and basic 404/204 status codes on the path-variable endpoints.

**What did I deliberately not test?** I didn't write a full `@SpringBootTest` with a real
H2-backed integration test exercising the repository's derived queries against an actual
database — `@WebMvcTest` mocks the service entirely, so `findByTransactionDateBetween`
and `findByCategory` are never run against real SQL. Given more time, that would be the
next test I'd add: a `@DataJpaTest` against the actual repository, since derived query
method names are a common source of silent bugs that mocked tests can't catch (a typo in
the method name still compiles and still "passes" a mocked test).

**Difference from `TransactionServiceTest`:** that suite is a pure Mockito unit suite
around `TransactionServiceImpl` with the repository mocked — it verifies business logic in
isolation (grouping, summing, date boundaries, delegation to the repository) and cannot
see anything about HTTP status codes, JSON shape, or request validation. My file adds the
controller layer those tests structurally cannot reach, plus coverage for the two pieces
that had no tests at all before I implemented them.

---

## 4. AI Tool Usage

**Which AI tools did you use?** [YOUR ANSWER — e.g. Claude, ChatGPT, Copilot]

**Give two or three specific examples of how you used AI on this project.**
[PERSONALIZE — example structure below]
- I asked it to walk the whole codebase top-to-bottom and flag every gap, TODO, and
  inconsistency before I touched anything, rather than asking it to "fix the bug" — I
  wanted the full list before deciding priority.
- For the `BudgetCalculator` implementation, I had it explain two approaches (full sort vs.
  heap-based top-K) with the tradeoffs, and picked the simpler one myself given the small,
  fixed number of categories.
- [Add your own — what did you ask for, what came back, what did you change or reject?]

**Describe a moment where AI gave you something wrong, incomplete, or subtly misleading.**
[YOUR ANSWER — be specific. e.g.: did it suggest a fix that broke something else? miss an
edge case? assume something about the data that wasn't true?]

**What is your general philosophy on using AI when writing backend code?**
[YOUR ANSWER]

---

## 5. What You'd Do Next

If I had two more days:

1. **`@DataJpaTest` integration coverage for the repository layer** — the derived query
   methods (`findByAccountId`, `findByTransactionDateBetween`, `findByCategory`) are
   currently only exercised through mocks; a real H2-backed test would catch a typo'd
   method name or an unintended query semantics change that no current test can see.
2. **Pagination on `GET /api/transactions`** — it returns every transaction in the system
   unbounded. Fine for a demo dataset, not fine once there are real users with months of
   history.
3. **Structured error response shape** — `GlobalExceptionHandler` currently returns a flat
   `Map<String,String>`; a real API would want a consistent error envelope (code, message,
   field-level details) shared across all exception types, including a 404 handler for
   unknown transaction IDs on delete (currently `deleteById` on a missing ID won't throw,
   it silently no-ops, which is arguably the wrong behaviour for a DELETE endpoint).

**Biggest remaining risk or weakness:** the repository-layer derived queries are untested
against a real database, as noted above. Everything currently green is green against
mocks; a query-method typo would still "pass."
