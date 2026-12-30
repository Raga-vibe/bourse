-- Listed symbols: fictional companies named after Nigerian cities.
INSERT OR IGNORE INTO symbols (symbol, name, ref_price, band_pct) VALUES
    ('OFFA',  'Offa Textiles Plc',        2500, 20),
    ('MINNA', 'Minna Solar Holdings',     4200, 20),
    ('LAGOS', 'Lagos Harbour Logistics', 11850, 15),
    ('ILRN',  'Ilorin Agro Mills',         980, 25);

-- Liquidity bots. Humans register themselves from the dashboard.
INSERT OR IGNORE INTO traders (trader, kind, start_cash) VALUES
    ('mm_alpha',   'bot', 50000000),
    ('mm_beta',    'bot', 50000000),
    ('noise_kemi', 'bot', 10000000),
    ('noise_tobi', 'bot', 10000000),
    ('momo_ade',   'bot', 10000000);
