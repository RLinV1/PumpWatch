// A symbol the context routes accept: 1-5 letters with an optional share-class suffix, such as BRK.B.
// The backend stores dotted tickers too, so a BRK.B flag gets its price, news and sentiment panels.
export const SYMBOL = /^[A-Z]{1,5}(?:\.[A-Z]{1,2})?$/;
