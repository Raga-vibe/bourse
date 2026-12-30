-- Listed symbols: made-up companies. Prices are fictional.
INSERT OR IGNORE INTO symbols (symbol, name, ref_price, band_pct) VALUES
    ('ZEPH', 'Zephyr Robotics',     2500, 20),
    ('KOI',  'Koi Biotech',         4200, 20),
    ('NOVA', 'Nova Fusion Energy', 11850, 15),
    ('QBIT', 'Qubit Labs',           980, 25);

-- Liquidity bots. Humans register themselves from the dashboard.
INSERT OR IGNORE INTO traders (trader, kind, start_cash) VALUES
    ('mm_alpha',  'bot', 50000000),
    ('mm_beta',   'bot', 50000000),
    ('noise_one', 'bot', 10000000),
    ('noise_two', 'bot', 10000000),
    ('momentum',  'bot', 10000000);
