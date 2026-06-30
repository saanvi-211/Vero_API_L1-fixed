# Questions

---

## Java & Object-Oriented Design

**1.** `@MappedSuperclass` tells JPA that `Auditable` is not itself a persistable entity
and has no table of its own — instead, JPA flattens its fields (`createdAt`, `updatedAt`)
directly into the table of whichever entity extends it, as if those columns had been
declared on the subclass itself. If you removed the annotation, JPA would no longer know
what to do with the class at all: a plain abstract Java class with no JPA annotation isn't
mapped to anything, so `createdAt`/`updatedAt` would simply vanish from the generated
schema (or, if you instead made it a real `@Entity`, JPA would try to create a separate
table for it and a join relationship, which is not what you want here). Putting the fields
in a shared abstract class rather than duplicating them on `Transaction` and `Account`
avoids copy-pasting the same two columns and the same `@PrePersist`/`@PreUpdate` lifecycle
methods onto every entity — when a third entity is added later, it gets identical,
correct auditing behaviour for free just by extending the class, instead of relying on
every engineer to remember to copy the boilerplate correctly.

**2.** The interface isn't boilerplate, it's a seam. With only one implementation today it
looks redundant, but it buys you the ability to swap implementations without touching the
controller: a concrete example here is testing — `TransactionServiceTest` injects a mock
`TransactionRepository` into a real `TransactionServiceImpl`, but if the controller
depended on the concrete class directly, you'd lose the ability to substitute a test
double of the *service* itself in a `@WebMvcTest` (which is exactly what `@MockBean
TransactionService` does in `TransactionCandidateTest` — mocking an interface, not a
concrete class). Beyond testing, it also means you could later add a
`CachingTransactionService` decorator or a second implementation behind a feature flag
without changing a single line of the controller.

**3.** `@Enumerated(EnumType.STRING)` produces a `VARCHAR` column where each row stores the
literal enum constant name as text — `'FOOD'`, `'TRANSPORT'`, etc. — rather than an
ordinal integer. If a developer adds a new constant to the `Category` enum (say,
`SUBSCRIPTIONS`) but doesn't think about migration, nothing breaks immediately for new
rows — the new string just gets written. The real risk is the other direction: if someone
ever *removes* or *renames* an existing constant, every row already in the database still
has the old string value, and deserializing those rows will throw an
`IllegalArgumentException` at runtime because Java can no longer map that string back to
an enum constant. `EnumType.STRING` trades a small amount of storage and a few bytes per
row for being resilient to *reordering* the enum (unlike `EnumType.ORDINAL`, where adding
a constant in the middle silently corrupts the meaning of every existing row), but it does
not protect you from renaming or removing values without a data migration.

**4.** This is the static factory / utility class pattern: a `final` class (so it can't be
subclassed), a private constructor (so it can't be instantiated), and a single static
method, used for a pure, stateless transformation with no need for instance state or
polymorphism. It's appropriate here because there's no meaningful "instance" of a budget
calculation — it's a pure function from inputs to output, and forcing it into an
injectable `@Service` bean just to call one static-shaped method would be unnecessary
ceremony. In my implementation, the intermediate step is a `Map<Category, BigDecimal>`
built via `Collectors.groupingBy` + `Collectors.reducing` — grouping by category and
summing amounts in a single pass — before sorting that map's entries by value and
collecting the top N into a `LinkedHashMap`, which is what preserves the sorted order in
the final returned map.

---

## Spring Boot & REST API Design

**5.** Returning `ResponseEntity<Transaction>` exposes the JPA entity directly over the
wire. That's specifically what I fixed: it couples your public API contract to your
persistence model, so any change to the entity (a new audit column, a new relationship, a
field renamed for a database reason) silently changes what clients see, with no
intermediate layer to catch it. A DTO protects against exactly that — it's an explicit,
versioned contract you control independently of storage concerns, and it lets you decide
deliberately what to expose (note the original `TransactionResponse` was actually
*missing* `accountId` and `category`, which I also had to add — the DTO had drifted out of
sync with what clients actually need). Returning entities directly also risks accidental
lazy-loading exceptions if a `@ManyToOne`/`@OneToMany` relationship is ever added and
serialized outside an active transaction.

**6.** The request hits `TransactionController#createTransaction`, where `@Valid` triggers
Jakarta Bean Validation against the `TransactionRequest` DTO's annotations
(`@NotNull`, `@DecimalMin`, etc.) before the method body even runs. If valid, the
controller calls `TransactionService#createTransaction`, the interface, which delegates to
`TransactionServiceImpl`, which builds a `Transaction` entity from the request and calls
`TransactionRepository#save`, the Spring Data JPA layer, which issues the actual INSERT via
Hibernate. The result flows back up: repository returns the saved entity (now with a
generated ID), the service returns it to the controller, and the controller maps it to a
`TransactionResponse` before sending the HTTP response. If `@Valid` were removed, an
invalid payload — say a negative amount or a missing description — would sail straight
through to the database layer; you'd either get a confusing low-level constraint violation
from Hibernate/H2 (if a DB-level `nullable = false` catches it) or, worse, silently
persist bad data if there's no constraint backing it up.

**7.** Spring's stereotype annotations all register a bean identically under the hood —
`@RestController`, `@Service`, and `@Repository` are all meta-annotated with `@Component`.
The distinction is purely documentation-for-humans plus a few targeted behavioural
extras: `@RestController` additionally tells Spring MVC to treat return values as response
bodies rather than view names, and `@Repository` enables Spring's automatic translation of
persistence-specific exceptions (e.g. a JDBC `SQLException`) into Spring's unchecked
`DataAccessException` hierarchy. But the bigger value is communicative: a developer
scanning the codebase can immediately tell which layer a class belongs to — controller,
business logic, or data access — without reading its internals, which matters a lot once a
codebase has dozens of classes.

**8.** It should return a 400 Bad Request — `month=13` is a malformed request, not a
server failure. Before my fix, nothing validated this, so it reached
`LocalDate.of(year, month, 1)` inside the service and threw an uncaught
`DateTimeException`, which Spring's default handling converts into a 500 — masking a
client error as a server error. Responsibility belongs at the controller boundary, as
close to the edge as possible, so bad input never reaches business logic at all. I
implemented it with `@Min(1) @Max(12)` on the `month` `@RequestParam`, `@Validated` on the
controller class (required for Spring to apply method-parameter validation to
`@RequestParam`s), and a `@RestControllerAdvice` that maps the resulting
`ConstraintViolationException` to a 400 with a useful message.

---

## Data Access & SQL

**9.** At startup, Spring Data JPA scans every method declared on a repository interface
that doesn't match a method it already provides (like `findAll`), parses the method name
according to its query-derivation grammar (`findBy` + property name, optionally chained
with `And`/`Or`/`Between`/etc.), and generates the corresponding JPQL/SQL query against the
entity's mapped fields — `findByAccountId` becomes, roughly, `SELECT t FROM Transaction t
WHERE t.accountId = ?1`. It validates these at startup by checking the property names
exist on the entity, which is exactly why the previously broken
`findByCategoryAndMonth` call would have failed (there's no `month` property on
`Transaction` — only `transactionDate`). I'd reach for an explicit `@Query` instead of a
derived method name once the logic gets too complex to express in a method name cleanly —
multi-table joins, native SQL features, or anything where the derived name would become
unreadably long.

**10.** The bug was in the comparison at the start of the month: the filter used
`t.getTransactionDate().isAfter(startOfMonth)`, which is strictly-greater-than, so a
transaction dated exactly on the 1st of the month was excluded — `isAfter` returns `false`
when the dates are equal. The fix uses `!isBefore(startOfMonth)`, which is inclusive. The
input that reliably exposes this class of bug is a value sitting exactly on a boundary —
here, a transaction dated on day 1 of the target month (the existing test
`testCalculateMonthlySpend_includesFirstDayOfMonth` does exactly this). This bug class is
common in date/time logic because developers reach for `isAfter`/`isBefore` (or `<`/`>`)
when they mean "on or after" / "on or before," and the bug is invisible for every date
that isn't exactly on the boundary — which is most test data, unless someone deliberately
writes a boundary-value test.

**11.** Change `spring.datasource.url` to a PostgreSQL JDBC URL
(`jdbc:postgresql://host:port/dbname`), `spring.datasource.driver-class-name` to
`org.postgresql.Driver`, and `spring.jpa.database-platform` to
`org.hibernate.dialect.PostgreSQLDialect`, all in `application.properties` (or, better, an
environment-specific `application-prod.properties` so local H2 config stays untouched).
Add the `org.postgresql:postgresql` Maven dependency in place of (or alongside) the H2
runtime dependency. Critically, change `spring.jpa.hibernate.ddl-auto` away from
`create-drop` to `validate` (or remove it and manage schema via a migration tool like
Flyway/Liquibase). The risk of leaving `create-drop` in production is exactly what the
name says: Hibernate drops and recreates the entire schema on every application restart,
which means a single deploy or crash-restart silently destroys all production data.

---

## Testing

**12.** `@Mock` creates a Mockito test double for `TransactionRepository` — a fake
implementation where every method returns a default/null value unless explicitly stubbed
with `when(...).thenReturn(...)`. `@InjectMocks` then constructs the real
`TransactionServiceImpl` and injects that mock into its constructor in place of a real
repository, so the service's actual logic runs, but every call it makes to the database
layer is intercepted and controlled by the test. This setup can catch bugs in the
service's own logic — wrong filtering, wrong aggregation, wrong delegation to the
repository, wrong handling of empty/missing results (exactly the categories of bug this
project actually had). It cannot catch anything about whether the repository's *real*
SQL/JPQL is correct, whether the database schema matches the entity mapping, or anything
about the HTTP layer — status codes, serialization, request validation — since the
controller is never invoked in this test at all.

**13.** No. Service tests verify business logic with the database and HTTP layers both
removed from the picture; they say nothing about whether the API actually behaves
correctly from a client's perspective. A concrete example from this project: the original
`POST /api/transactions` endpoint returned the bare `Transaction` entity instead of
`TransactionResponse`, and the original `TransactionResponse` was missing `accountId` and
`category`. Every test in `TransactionServiceTest` passed throughout that entire time,
because the service layer's logic was correct — it built the entity and saved it fine. A
`MockMvc` controller test asserting on the actual JSON response body (which is what I
added in `TransactionCandidateTest`) is the only kind of test that would have caught either
bug, because it's the only level that looks at what's actually serialized back to the
caller.

**14.** I started with `BudgetCalculator`'s tests rather than the controller tests, because
it was the piece with zero prior coverage and the most isolated, fastest-to-write
behaviour — and because writing the "empty list" and "topN larger than available
categories" edge cases first forced me to actually decide what those edge cases should do
*before* finalizing the implementation, rather than writing the implementation and
retrofitting tests to match whatever it happened to do. Writing the boundary cases first
is generally how I approach unfamiliar logic: it turns "what should this do" into a
concrete, checkable assertion before I trust myself to have implemented it correctly.

---

## AI & Modern Engineering

**15.** [PERSONALIZE THIS ANSWER]

Two concrete examples to adapt to your own actual workflow:
- I used AI to do an initial full read-through of the codebase and list every TODO,
  inconsistency, and suspicious pattern before deciding what to prioritise, then verified
  each claim myself by reading the actual file rather than trusting the summary.
- For the `monthly-spend` boundary bug specifically, I had it explain *why* `isAfter` vs.
  `!isBefore` differ at the boundary, then wrote the one-line fix myself and checked it
  against the existing test that already encoded the expected behaviour.

For "immediately trustworthy" vs. "needed scrutiny": [give one real example of each from
your own session — e.g., the static-method/stream-sorting approach for `BudgetCalculator`
was easy to verify by reading it line by line and reasoning about a small worked example
by hand; something more subtle, like a suggested validation approach or exception-handling
choice, may have needed checking against how Spring actually wires up `@Validated` request-
param validation before trusting it].
