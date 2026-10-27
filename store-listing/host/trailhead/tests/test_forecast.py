import unittest
from datetime import datetime

from trailhead.forecast import Hour, best_window, merge

START = datetime(2026, 10, 31, 0)


def day(rain_from=12, wind=14.0):
    return {START.replace(hour=h): Hour(START.replace(hour=h), 9.0 + h / 4, wind, h >= rain_from) for h in range(24)}


class ForecastTests(unittest.TestCase):
    def test_merges_two_stations(self):
        self.assertEqual(len(merge(day(), day(), START)), 24)

    def test_rain_wins_ties(self):
        hours = merge(day(rain_from=12), day(rain_from=10), START)
        self.assertTrue(hours[10].rain)

    def test_picks_the_dry_morning(self):
        hours = merge(day(rain_from=11), day(rain_from=11), START)
        self.assertEqual(best_window(hours[6:]), (6, 11))

    def test_wind_cap_is_exclusive(self):
        hours = merge(day(wind=25.0), day(wind=25.0), START)
        self.assertIsNone(best_window(hours))

    def test_skips_missing_hours(self):
        a = day()
        del a[START.replace(hour=3)]
        self.assertEqual(len(merge(a, {}, START)), 23)


if __name__ == "__main__":
    unittest.main()
