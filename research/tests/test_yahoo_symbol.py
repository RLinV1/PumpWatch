from portfolio_risk.data.market_data import yahoo_symbol


def test_share_classes_use_yahoos_dash():
    assert yahoo_symbol("BRK.B") == "BRK-B"
    assert yahoo_symbol("AAPL") == "AAPL"
