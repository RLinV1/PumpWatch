# The opening hour in the volume baseline

December 31, 2026. Follow-up to #202, which made the 9 o'clock New York hour count as half an hour of volume in the
seven-day baseline when its first trade came at 9:30 or later.

## Why one replay pump dropped from 65 to 55

The synthetic tapes in `MarketScenarios` trade at a flat rate from 9:30. Their history day runs 90 minutes, from 9:30
to 11:00, so it fills the 9 o'clock hour for 30 minutes and the 10 o'clock hour for 60. Before #202 the baseline
divided those 90 minutes of volume by two full hours, so it read 75% of the true rate and every volumeRatio on the
event day came out about a third too high. #202 removed that undercount. The PUMP_SLOW episode that fell from 65 to
55 is a slow pump on 4 to 15 times normal volume, and its old score rested on the inflated ratio. Nothing else in the
replay changed: normal episodes flagged 4 of 21 before and after.

So the drop is not a bug in #202. It shows that slow, low-volume pumps sit close to the flag level, which is already
known from the detection benchmark. No threshold was changed for it, since the tapes are synthetic.

## What real data could still show

Real volume is not flat: the first half hour usually trades well above the midday rate. Counting that half hour at
its true rate raises the baseline a little for the rest of the day, which lowers midday ratios. Whether that costs
real pumps is a question for real bars, which the cloud machine cannot reach.

`bars-bench` (and `real-bench`) now score the real bars twice, with the shipped half-hour opening and with the full
hour from before #202, and print one verdict line: keep the shipped baseline unless the old one flags more pump
episodes without flagging more episodes of the other classes. The rule was written before any real run. Episodes
whose flag differs between the two are listed by id. The shipped baseline is never lower than the old one, so it can
only flag fewer episodes.

Yahoo keeps one-minute bars for the last 30 days only, and every labeled episode ended before that, so with the
default keyless fetch the line reads "not measured". It gets numbers from minute bars that cover labeled episodes,
which today means the optional Alpaca path.

Before this change the Python benchmark still used the old full-hour baseline, so `real-bench` measured a rule the
pipeline no longer ran. `pumpml.bars.hourly_baseline` now follows `Ctx.sessionCover`, and its tests repeat the cases
in `CtxOpeningHourTest` (winter and summer time, pre-market trades, the hour data began in).

```bash
cd ml
pip install -r requirements-yahoo.txt
python -m pumpml real-fetch
python -m pumpml real-bench   # see "opening hour baseline (#202)" in ml/data/real-bench/report.md
```

## Pre-market and after-hours trades (fixed after #208)

A review of the pipeline found a larger effect on the same baseline. Alpaca streams pre-market and after-hours prints,
and the connector forwards them all, so every hour from 4:00 to 20:00 New York time with any trade counted as a full
active hour. Those hours are thin, so the seven-day rate read well under the regular session's, and every session
volumeRatio read high: with ten times as much volume per hour in the session as outside it, about 2.5 times too high.
A single pre-market print in the 9 o'clock hour also kept #202's half-hour opening from ever applying live.

Now only trades from 9:30 to 16:00 New York time on weekdays enter the volume baseline (`Session.regular`), in the
pipeline and in `pumpml.bars.hourly_baseline` alike, so live and the real-data benchmark compute the same rate. Yahoo's
minute bars already left out extended hours; Alpaca's bars did not. Mentions still count at any hour. After-hours
prints no longer move a day's close in the run-up signals either, so "since the last close" means the session close.

This lowers live session ratios toward what the rules were written against, so live flags may drop. The replay and
synthetic tapes trade inside the session only and are unchanged by it. No threshold was changed.
