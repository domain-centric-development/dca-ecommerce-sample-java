package dev.domaincentric.sample.ecommerce.checkout.application.shared;

import dev.domaincentric.dca.buildingblocks.application.OutputPortException;
import java.io.Serial;

/**
 * Raised when Inventory could not take back the stock an order reserved.
 *
 * <p>Part of the {@link StockReservationPort} contract: the adapter raises it, the use case catches
 * it. Giving a reservation back is the compensation of an order that was not placed, so a refused
 * release is logged, not answered: the caller is told why the order was not placed, and the stock
 * stays held until it is corrected. Any other failure of the release is no part of the contract and
 * travels on.
 */
public final class StockReleaseFailedException extends OutputPortException {

  @Serial private static final long serialVersionUID = 1L;

  public StockReleaseFailedException(final String reason, final Throwable cause) {
    super(reason, cause);
  }
}
