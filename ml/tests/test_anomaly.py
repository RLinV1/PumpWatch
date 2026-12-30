"""Unsupervised scorers on made-up data (no network)."""
import numpy as np

from pumpml import anomaly as A
from tests.test_crypto_bench import data_dir  # noqa: F401  (the made-up pump set)
from tests.test_natsd import _organic


def test_isolation_forest_scores_outliers_higher():
    rng = np.random.default_rng(0)
    X = rng.normal(0, 1, (3000, 4))
    f = A.IsolationForest(seed=1).fit(X)
    s = f.score(np.vstack([np.zeros((5, 4)), np.full((5, 4), 6.0)]))
    assert s[5:].min() > s[:5].max()
    assert ((s > 0) & (s < 1)).all()


def test_isolation_forest_is_reproducible_per_seed():
    X = np.random.default_rng(2).normal(0, 1, (500, 3))
    a = A.IsolationForest(seed=3).fit(X).score(X[:20])
    b = A.IsolationForest(seed=3).fit(X).score(X[:20])
    assert np.array_equal(a, b)


def test_pca_error_is_zero_inside_the_fitted_plane():
    rng = np.random.default_rng(0)
    base = rng.normal(0, 1, (1000, 3))
    X = np.hstack([base, base @ rng.normal(0, 1, (3, 5))])  # 8 columns that live in 3 dimensions
    m = A.PCAError().fit(X)
    assert m.score(X[:50]).max() < 1e-6
    off = X[:1].copy()
    off[0, 4] += 50
    assert m.score(off)[0] > 1


def test_c_matches_the_paper():
    assert A._c(1) == 0 and A._c(2) == 1
    assert abs(float(A._c(256)) - 10.24) < 0.01


def test_bench_with_and_without_organic_moves(tmp_path, data_dir):  # noqa: F811
    r = A.bench(data_dir, tmp_path / "missing", "25S")
    assert "isolation forest, rising only" in r["arms"] and r["organic_held_out"] == 0
    assert "not fetched" in A.markdown(r)
    r = A.bench(data_dir, _organic(tmp_path), "25S")
    assert r["organic_held_out"] == 4
    t = r["arms"]["isolation forest"]["targets"]["0.5"]
    assert t["organic_held_out"]["events"] == 4 and t["pumps"]["events"] == r["test_pumps"]
