"""Hourly forecast for one trail, merged from two weather stations."""
from dataclasses import dataclass
from datetime import datetime, timedelta


@dataclass
class Hour:
    at: datetime
    temp_c: float
    wind_kmh: float
    rain: bool


def merge(a, b, start, hours=24):
    """One reading per hour: the stations' average, and rain if either saw it."""
    out = []
    for h in range(hours):
        at = start + timedelta(hours=h)
        pair = [r for r in (a.get(at), b.get(at)) if r]
        if not pair:
            continue
        out.append(Hour(
            at=at,
            temp_c=sum(r.temp_c for r in pair) / len(pair),
            wind_kmh=sum(r.wind_kmh for r in pair) / len(pair),
            rain=any(r.rain for r in pair),
        ))
    return out


def best_window(hours, max_wind=25.0):
    """Longest dry stretch with wind under max_wind, as (first, last) hour."""
    best, run = None, []
    for hour in hours + [None]:
        if hour and not hour.rain and hour.wind_kmh < max_wind:
            run.append(hour)
            continue
        if run and (best is None or len(run) > best[1] - best[0]):
            best = (run[0].at.hour, run[-1].at.hour + 1)
        run = []
    return best
