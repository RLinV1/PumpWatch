# Hard negative holdout

The 12 entries in [events.csv](events.csv) use New York session dates. All begin after
the last episode in the checked-in label set. Here, a documented event means
the dated filing, corporate action or earnings release is confirmed. It still
needs trade, feed coverage and catalyst review before receiving a negative
label. Retail activity, thin trading and conflicting catalysts stay ambiguous.

The event windows are fixed before looking at scorer output. Earnings reports
after the close include the next regular session. Corporate actions include the
previous session and the first effective session. Investigate score changes
around the market open separately from reactions after a release.

## Local replay

1. Export licensed bars or trades locally. Record source, adjustment mode,
   feed, session coverage and missing intervals. For a split, evaluate both
   the split boundary and the vendor's adjusted history using separate run IDs.
2. Review each proposed negative against both the market tape and contemporaneous
   news. Assign `negative`, `ambiguous` or `insufficient-coverage`. Date and
   record the decision before scoring. Keep ambiguous and insufficient cases
   outside false-alarm denominators.
3. For each accepted case, pick a control session for the same ticker and session
   type. Use an independently confirmed news-free day within 28 calendar days
   and within a factor of two of pre-event median dollar volume.
4. Run the same rules and candidate on matched controls and held-out events.
   Report chronological results separately from the subset of tickers absent
   from the training manifest. Keep raw licensed records and replay exports local.

Use `python -m pumpml.holdout` from `ml/` to validate event dates and
list tickers absent from training. Use `--windows` with the local coverage
CSV to select control candidates. The CSV columns are
`ticker,day,session,dollar_volume,reviewed_quiet` for separately reviewed
sessions. Use median dollar volume for the same session type over the 20 prior
trading days. Each event's final session needs one of these baseline rows.
Select matched controls before running `pumpml shadow-eval`.
