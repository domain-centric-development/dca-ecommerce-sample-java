package dev.domaincentric.sample.ecommerce.specification;

import static org.junit.jupiter.api.Assertions.*;

import dev.domaincentric.dca.buildingblocks.ddd.tactical.*;
import dev.domaincentric.dca.buildingblocks.hexagonal.port.out.DomainEventPublisher;
import dev.domaincentric.dca.spring.InMemoryTransactionBoundary;
import dev.domaincentric.sample.ecommerce.checkout.adapter.outgoing.persistence.InMemoryCheckoutSessionRepository;
import dev.domaincentric.sample.ecommerce.checkout.application.cartsync.synccheckoutwithcart.*;
import dev.domaincentric.sample.ecommerce.checkout.application.checkoutcompletion.confirmcheckout.*;
import dev.domaincentric.sample.ecommerce.checkout.application.checkoutcompletion.getcheckoutreview.*;
import dev.domaincentric.sample.ecommerce.checkout.application.session.startcheckout.*;
import dev.domaincentric.sample.ecommerce.checkout.application.shared.*;
import dev.domaincentric.sample.ecommerce.checkout.domain.event.CheckoutConfirmed;
import dev.domaincentric.sample.ecommerce.checkout.domain.model.*;
import dev.domaincentric.sample.ecommerce.checkout.domain.service.*;
import dev.domaincentric.sample.ecommerce.sharedkernel.domain.model.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;

@org.junit.jupiter.api.condition.EnabledIfSystemProperty(
    named = "specification.path",
    matches = ".+",
    disabledReason = "shared specification not supplied (-Pspecification.path)")
class CheckoutSpecificationTest {
  private static final java.util.Currency EUR = java.util.Currency.getInstance("EUR");

  @TestFactory
  Stream<DynamicTest> vectors() throws Exception {
    var tests = new ArrayList<DynamicTest>();
    for (var v :
        SharedSpecificationTest.JSON.readTree(
            SharedSpecificationTest.ROOT.resolve("vectors/checkout.json").toFile())) {
      String id = v.path("id").asText();
      var vector = v;
      tests.add(DynamicTest.dynamicTest(id, () -> run(id, vector)));
    }
    return tests.stream();
  }

  void run(String id, com.fasterxml.jackson.databind.JsonNode vector) throws Exception {
    // A vector carries values where the case is a function of values — the repricing and total
    // cases
    // below. The behaviour cases carry an id only: a transition or a race is not a number, and a
    // flag
    // standing in for one would say less than it looks like. Their fixture uses the defaults.
    // The repository hands out copies, as a database does: the session is stored ready, and every
    // state the case asserts is read back
    var f = new Fixture(vector);
    var session = f.start();
    ready(session);
    session.clearDomainEvents();
    f.repository.save(session);
    switch (id) {
      case "checkout.snapshot.unchanged-after-cart-edit",
          "checkout.cart-edit.does-not-create-session" -> {
        var snapshot = List.copyOf(session.lineItems());
        f.cart.addItem(
            f.product,
            dev.domaincentric.sample.ecommerce.cart.domain.model.Quantity.of(3),
            Price.of(f.price));
        var sync =
            new SyncCheckoutWithCartUseCase(
                f.repository,
                f,
                new ProductInfoPort() {
                  public Optional<String> getProductName(ProductId id) {
                    return Optional.of("Thing");
                  }

                  public Optional<String> getProductImageUrl(ProductId id) {
                    return Optional.empty();
                  }
                },
                f.events,
                new InMemoryTransactionBoundary());
        assertFalse(sync.execute(new SyncCheckoutWithCartCommand(f.cart.id().value())).synced());
        assertEquals(snapshot, session.lineItems());
        assertEquals(
            session.id(), f.repository.findActiveByCartId(session.cartId()).orElseThrow().id());
      }
      case "checkout.restart.supersedes-open-session", "checkout.superseded.confirm-rejected" -> {
        var next = f.start();
        assertNotEquals(session.id(), next.id());
        assertEquals(CheckoutSessionStatus.SUPERSEDED, f.stored(session).status());
        int events = f.events.published.size();
        assertInstanceOf(
            ConfirmCheckoutResult.CheckoutNotModifiable.class, f.attemptConfirm(session));
        assertEquals(events, f.events.published.size());
      }
      case "checkout.abandon.preserves-cart" -> {
        String snapshot = f.cart.items().get(0).positionSnapshot();
        var abandoned = StoredCheckoutSessions.withStatus(session, CheckoutSessionStatus.ABANDONED);
        f.repository.save(abandoned);
        assertEquals(snapshot, f.cart.items().get(0).positionSnapshot());
        assertNotEquals(abandoned.id(), f.start().id());
        assertEquals(CheckoutSessionStatus.ABANDONED, abandoned.status());
      }
      case "checkout.completed.not-superseded" -> {
        f.confirm(session);
        var completed = StoredCheckoutSessions.completed(f.stored(session), "order");
        f.repository.save(completed);
        f.start();
        assertEquals(
            CheckoutSessionStatus.COMPLETED,
            f.repository.findById(completed.id()).orElseThrow().status());
      }
      case "checkout.confirm.price-changed" -> {
        var totals = session.totals();
        int events = f.events.published.size();
        var shown = f.reviewOf(session);
        f.price = Money.of(new java.math.BigDecimal(vector.path("newUnitPrice").asText()), EUR);
        var failure = f.attemptConfirm(session, shown);
        assertTrue(
            failure instanceof ConfirmCheckoutResult.PriceChangedSinceReview
                || failure instanceof ConfirmCheckoutResult.OrderChangedSinceReview,
            "refused as changed since the review: " + failure);
        assertFalse(vector.path("accept").asBoolean());
        assertEquals(
            vector.path("errors").asInt(),
            failure instanceof ConfirmCheckoutResult.PriceChangedSinceReview ? 1 : 0);
        var stored = f.stored(session);
        assertEquals(CheckoutSessionStatus.ACTIVE, stored.status());
        assertEquals(totals, stored.totals());
        assertTrue(session.domainEvents().isEmpty());
        assertEquals(events, f.events.published.size());
      }
      case "checkout.confirm.out-of-stock" -> {
        var totals = session.totals();
        int events = f.events.published.size();
        if (vector.hasNonNull("newUnitPrice")) {
          f.price = Money.of(new java.math.BigDecimal(vector.path("newUnitPrice").asText()), EUR);
        }
        if (vector.hasNonNull("newStock")) {
          f.stock = vector.path("newStock").asInt();
        }
        var failure =
            assertInstanceOf(
                ConfirmCheckoutResult.CheckoutValidation.class, f.attemptConfirm(session));
        assertEquals(f.product, failure.validation().errors().get(0).productId());
        assertFalse(vector.path("accept").asBoolean());
        assertEquals(vector.path("errors").asInt(), failure.validation().errors().size());
        var stored = f.stored(session);
        assertEquals(CheckoutSessionStatus.ACTIVE, stored.status());
        assertEquals(totals, stored.totals());
        assertTrue(session.domainEvents().isEmpty());
        assertEquals(events, f.events.published.size());
      }
      case "checkout.confirm.unchanged", "checkout.confirmed-event.total" -> {
        f.confirm(session);
        var confirmed = (CheckoutConfirmed) f.events.published.getLast();
        assertTrue(vector.path("accept").asBoolean());
        assertEquals(
            Money.of(new java.math.BigDecimal(vector.path("total").asText()), EUR),
            session.totals().total());
        assertEquals(session.totals().total(), confirmed.totalAmount());
      }
      case "checkout.replacement.confirmation-wins" -> race(f, session, true);
      case "checkout.replacement.replacement-wins" -> race(f, session, false);
      default -> fail("Vector has no adapter: " + id);
    }
  }

  void race(Fixture f, CheckoutSession session, boolean confirmationWins) throws Exception {
    f.events.armed = true;
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () -> {
                if (confirmationWins) f.confirm(session);
                else f.start();
              });
      assertTrue(f.events.entered.await(5, TimeUnit.SECONDS));
      var attempted = new CountDownLatch(1);
      var second =
          executor.submit(
              () -> {
                attempted.countDown();
                return confirmationWins ? f.start() : f.attemptConfirm(session);
              });
      assertTrue(attempted.await(5, TimeUnit.SECONDS));
      // A start that comes second cannot finish while the confirmation holds the repository
      // operation; a confirmation that comes second to a replacement may already be refused — it
      // checks the session before it reserves any stock.
      if (confirmationWins) assertFalse(second.isDone());
      f.events.release.countDown();
      first.get(5, TimeUnit.SECONDS);
      if (confirmationWins) {
        second.get(5, TimeUnit.SECONDS);
        assertEquals(CheckoutSessionStatus.CONFIRMED, f.stored(session).status());
      } else {
        assertInstanceOf(
            ConfirmCheckoutResult.CheckoutNotModifiable.class, second.get(5, TimeUnit.SECONDS));
        assertEquals(CheckoutSessionStatus.SUPERSEDED, f.stored(session).status());
      }
    } finally {
      f.events.release.countDown();
    }
  }

  static void ready(CheckoutSession s) {
    s.submitBuyerInfo(new BuyerInfo("a@b.de", "Ada", "Lovelace", "123"));
    s.submitDelivery(
        DeliveryAddress.of("Street 1", "Town", "12345", "DE"),
        new ShippingOption("free", "Free", "Tomorrow", Money.euro(0)));
    s.submitPayment(PaymentSelection.of(PaymentProviderId.of("invoice")));
  }

  static class Fixture implements CartDataPort, CheckoutArticleDataPort {
    final ProductId product = ProductId.generate();
    final dev.domaincentric.sample.ecommerce.cart.domain.model.ShoppingCart cart =
        dev.domaincentric.sample.ecommerce.cart.domain.model.ShoppingCart.create(
            dev.domaincentric.sample.ecommerce.cart.domain.model.CartId.generate(),
            dev.domaincentric.sample.ecommerce.cart.domain.model.CustomerId.of("specification"));
    final InMemoryCheckoutSessionRepository repository = new InMemoryCheckoutSessionRepository();
    final Publisher events = new Publisher();
    Money price;
    int stock;

    Fixture(com.fasterxml.jackson.databind.JsonNode vector) {
      this.price =
          vector.hasNonNull("unitPrice")
              ? Money.of(new java.math.BigDecimal(vector.path("unitPrice").asText()), EUR)
              : Money.euro(10);
      this.stock = vector.hasNonNull("stock") ? vector.path("stock").asInt() : 100;
      cart.addItem(
          product,
          dev.domaincentric.sample.ecommerce.cart.domain.model.Quantity.of(
              vector.hasNonNull("quantity") ? vector.path("quantity").asInt() : 2),
          Price.of(price));
    }

    CheckoutSession start() {
      var result =
          assertInstanceOf(
              StartCheckoutResult.Started.class,
              new StartCheckoutUseCase(
                      this,
                      new CheckoutCartFactory(),
                      this,
                      repository,
                      events,
                      new InMemoryTransactionBoundary())
                  .execute(new StartCheckoutCommand(cart.id().value(), cart.customerId().value())));
      return repository.findById(CheckoutSessionId.of(result.sessionId())).orElseThrow();
    }

    /** The session as the repository holds it now. */
    CheckoutSession stored(CheckoutSession session) {
      return repository.findById(session.id()).orElseThrow();
    }

    /** Places the order, which must be placed. */
    void confirm(CheckoutSession session) {
      assertInstanceOf(ConfirmCheckoutResult.Confirmed.class, attemptConfirm(session));
    }

    ConfirmCheckoutResult attemptConfirm(CheckoutSession session) {
      return attemptConfirm(session, reviewOf(session));
    }

    ConfirmCheckoutResult attemptConfirm(CheckoutSession session, String reviewFingerprint) {
      return new ConfirmCheckoutUseCase(
              repository,
              this,
              new CheckoutPricing(),
              events,
              new InMemoryTransactionBoundary(),
              new StockAlwaysReserved(),
              new PaymentAlwaysAuthorized())
          .execute(
              new ConfirmCheckoutCommand(
                  session.id().value(), session.customerId().value(), reviewFingerprint));
    }

    /** The fingerprint of the session's review as it would be shown now. */
    String reviewOf(CheckoutSession session) {
      return assertInstanceOf(
              GetCheckoutReviewResult.Found.class,
              new GetCheckoutReviewUseCase(repository, this, new CheckoutPricing())
                  .execute(
                      new GetCheckoutReviewQuery(
                          session.id().value(), session.customerId().value())))
          .fingerprint();
    }

    public Optional<CartData> findById(CartId id, CustomerId customer) {
      return Optional.of(
          new CartData(
              id,
              customer,
              cart.items().stream()
                  .map(
                      i ->
                          new CartData.CartItemData(
                              i.productId(),
                              i.priceAtAddition(),
                              i.quantity().value(),
                              i.positionSnapshot()))
                  .toList(),
              cart.isActive()));
    }

    public Optional<CartId> findActiveCartIdOf(CustomerId customer) {
      return Optional.of(CartId.of(cart.id().value()));
    }

    public Map<ProductId, CheckoutArticle> getArticleData(Collection<ProductId> ids) {
      return ids.stream()
          .collect(
              Collectors.toMap(
                  i -> i, i -> new CheckoutArticle(i, "Thing", price, stock, true, null)));
    }
  }

  /** Stock the vectors do not race for: every reservation is granted, every release accepted. */
  static class StockAlwaysReserved implements StockReservationPort {
    public Optional<ProductId> reserve(List<Line> lines) {
      return Optional.empty();
    }

    public void release(List<Line> lines) {}
  }

  /** A payment the vectors do not race for: every way to pay authorizes every total. */
  static class PaymentAlwaysAuthorized implements PaymentProviderRegistry {
    public Optional<PaymentProvider> findById(PaymentProviderId providerId) {
      return Optional.of(
          new PaymentProvider() {
            public PaymentProviderId providerId() {
              return providerId;
            }

            public String displayName() {
              return "Always authorized";
            }

            public String initiatePayment(CheckoutSessionId sessionId, Money amount) {
              return "pay-" + sessionId.value();
            }

            public PaymentResult confirmPayment(String providerReference) {
              return PaymentResult.success(providerReference);
            }

            public PaymentResult cancelPayment(String providerReference) {
              return PaymentResult.success(providerReference);
            }

            public boolean isAvailable() {
              return true;
            }
          });
    }

    public List<PaymentProvider> findAll() {
      return List.of();
    }

    public List<PaymentProvider> findAvailable() {
      return List.of();
    }
  }

  static class Publisher implements DomainEventPublisher {
    final List<DomainEvent> published = new ArrayList<>();
    volatile boolean armed;
    final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);

    public void publish(DomainEvent event) {
      published.add(event);
    }

    public void publishAndClearEvents(AggregateRoot<?, ?> aggregate) {
      if (armed) {
        armed = false;
        entered.countDown();
        try {
          if (!release.await(5, TimeUnit.SECONDS))
            throw new IllegalStateException("Race release timed out");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
      }
      published.addAll(aggregate.domainEvents());
      aggregate.clearDomainEvents();
    }
  }
}
