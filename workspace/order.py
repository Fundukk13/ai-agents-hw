"""Module for order calculations.

The original implementation contained two bugs that caused the unit tests
to fail:

1. The discount was subtracted as a raw percentage value instead of a
   percentage of the total price.
2. No validation was performed on the discount value, so negative or
   values greater than 100 were accepted.

The updated implementation below:

* Calculates the discount as ``total * discount_percent / 100``.
* Validates that the discount percentage is between 0 and 100
  inclusive, raising :class:`ValueError` otherwise.
* Includes type hints and a small docstring explaining the behaviour.
"""

from __future__ import annotations


def calculate_total(prices: list[float], discount_percent: float) -> float:
    """Return the total price after applying a discount.

    Parameters
    ----------
    prices:
        Iterable of item prices.
    discount_percent:
        Discount in percent (e.g. ``10`` for ten percent). Must be in the
        range ``0`` to ``100`` inclusive.

    Returns
    -------
    float
        The discounted total.

    Raises
    ------
    ValueError
        If ``discount_percent`` is outside the valid range.
    """
    if not 0 <= discount_percent <= 100:
        raise ValueError("Discount percent must be between 0 and 100")

    total = sum(prices)
    discount = total * discount_percent / 100
    return total - discount
