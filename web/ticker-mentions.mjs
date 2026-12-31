const FINANCE = /\b(stock|shares?|earnings|revenue|profit|trading|invest|bullish|bearish|market|buy|sell|rally|price)\b/i;

export function mentionedTickers(text) {
  const tickers = new Set();
  // a share class stays on the symbol ($BRK.B is BRK.B), as the Java ticker linker reads it
  for (const match of text.matchAll(/(?<![\w$])\$([A-Za-z]{1,5}(?:\.[A-Za-z]{1,2})?)(?![A-Za-z0-9])/g)) tickers.add(match[1].toUpperCase());
  if (FINANCE.test(text)) for (const match of text.matchAll(/\b[A-Z]{1,5}(?:\.[A-Z]{1,2})?(?![A-Za-z0-9])/g)) tickers.add(match[0]);
  return tickers;
}
