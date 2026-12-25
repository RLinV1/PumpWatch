# Review pump flags

## Why

Reviewers need to see what happened before a flag and compare changes to the
detector without publishing extra alerts. The landing page should show the
same workflow using clearly identified mock data.

## What changes

- Provide a captioned product film with user-controlled playback.
- Open the retained score history, evidence and feed status for a single flag.
- Compare an optional episode-balanced model with the rules offline. Record
  threshold choices, date cutoffs, coverage and matched control results.

## Impact

The flag read uses the existing run and flag ID. No new external data service
or alert delivery path is required. The production scorer remains unchanged.
