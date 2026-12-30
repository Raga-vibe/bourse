// Engine unit tests. No framework: each CHECK counts, and a failure exits 1.
#include <cstdio>
#include <sstream>
#include <string>

#include "../src/engine.hpp"
#include "../src/order_book.hpp"

using namespace bourse;

static int checks = 0, failures = 0;
#define CHECK(cond)                                                                 \
    do {                                                                            \
        ++checks;                                                                   \
        if (!(cond)) {                                                              \
            ++failures;                                                             \
            std::fprintf(stderr, "FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond);   \
        }                                                                           \
    } while (0)

static Order lim(OrderId id, const char* who, Side s, Price p, Qty q) {
    return Order{id, who, s, OrderType::Limit, p, q, id};
}
static Order typed(OrderId id, const char* who, Side s, OrderType t, Price p, Qty q) {
    return Order{id, who, s, t, p, q, id};
}

static void test_resting_and_spread() {
    OrderBook b("OFFA");
    CHECK(b.submit(lim(1, "a", Side::Buy, 1000, 10)).status == Status::Resting);
    CHECK(b.submit(lim(2, "b", Side::Sell, 1010, 5)).status == Status::Resting);
    Price bid, ask;
    CHECK(b.best_bid(bid) && bid == 1000);
    CHECK(b.best_ask(ask) && ask == 1010);
    CHECK(b.resting_orders() == 2);
}

static void test_price_time_priority() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Sell, 1005, 5));
    b.submit(lim(2, "b", Side::Sell, 1000, 5));  // better price, later
    b.submit(lim(3, "c", Side::Sell, 1000, 5));  // same price, even later
    Result r = b.submit(lim(4, "d", Side::Buy, 1010, 12));
    CHECK(r.status == Status::Filled);
    CHECK(r.trades.size() == 3);
    CHECK(r.trades[0].sell_id == 2 && r.trades[0].price == 1000 && r.trades[0].qty == 5);
    CHECK(r.trades[1].sell_id == 3 && r.trades[1].qty == 5);
    CHECK(r.trades[2].sell_id == 1 && r.trades[2].price == 1005 && r.trades[2].qty == 2);
    CHECK(b.resting_orders() == 1);  // 3 left on order 1
    CHECK(b.asks(5)[0].qty == 3);
}

static void test_trade_at_resting_price() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Buy, 1000, 10));
    Result r = b.submit(lim(2, "b", Side::Sell, 900, 4));  // aggressive seller
    CHECK(r.trades.size() == 1 && r.trades[0].price == 1000);
    CHECK(r.trades[0].aggressor == Side::Sell);
}

static void test_partial_then_rest() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Sell, 1000, 3));
    Result r = b.submit(lim(2, "b", Side::Buy, 1000, 10));
    CHECK(r.status == Status::Partial && r.filled == 3 && r.remaining == 7);
    Price bid;
    CHECK(b.best_bid(bid) && bid == 1000);
    CHECK(b.bids(1)[0].qty == 7);
}

static void test_market_and_ioc_never_rest() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Sell, 1000, 3));
    Result m = b.submit(typed(2, "b", Side::Buy, OrderType::Market, 0, 10));
    CHECK(m.status == Status::Partial && m.filled == 3 && m.remaining == 0);
    CHECK(b.resting_orders() == 0);
    Result empty = b.submit(typed(3, "b", Side::Buy, OrderType::Market, 0, 1));
    CHECK(empty.status == Status::Cancelled && empty.filled == 0);

    b.submit(lim(4, "a", Side::Sell, 1000, 2));
    Result ioc = b.submit(typed(5, "b", Side::Buy, OrderType::Ioc, 1000, 5));
    CHECK(ioc.filled == 2 && ioc.remaining == 0 && b.resting_orders() == 0);
}

static void test_fill_or_kill() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Sell, 1000, 3));
    b.submit(lim(2, "a", Side::Sell, 1001, 3));
    Result kill = b.submit(typed(3, "b", Side::Buy, OrderType::Fok, 1001, 7));
    CHECK(kill.status == Status::Cancelled && kill.trades.empty());
    CHECK(b.resting_orders() == 2);  // nothing touched
    Result fill = b.submit(typed(4, "b", Side::Buy, OrderType::Fok, 1001, 6));
    CHECK(fill.status == Status::Filled && fill.trades.size() == 2);
}

static void test_cancel() {
    OrderBook b("OFFA");
    b.submit(lim(1, "a", Side::Buy, 1000, 10));
    b.submit(lim(2, "a", Side::Buy, 1000, 10));
    Order gone{};
    CHECK(b.cancel(1, &gone) && gone.qty == 10);
    CHECK(!b.cancel(1));                      // twice is a no-op
    CHECK(b.bids(1)[0].orders == 1);
    CHECK(b.cancel(2));
    Price p;
    CHECK(!b.best_bid(p));                    // empty level removed
}

static void test_self_trade_prevention() {
    OrderBook b("OFFA");
    b.submit(lim(1, "raga", Side::Sell, 1000, 5));
    Result r = b.submit(lim(2, "raga", Side::Buy, 1000, 5));
    CHECK(r.trades.empty());
    CHECK(r.status == Status::Cancelled && r.reason == "self-trade prevented");
    CHECK(b.resting_orders() == 1);           // resting order untouched
}

static void test_rejections() {
    OrderBook b("OFFA");
    CHECK(b.submit(lim(1, "a", Side::Buy, 1000, 0)).status == Status::Rejected);
    CHECK(b.submit(lim(2, "a", Side::Buy, -5, 1)).status == Status::Rejected);
    b.submit(lim(3, "a", Side::Buy, 1000, 1));
    CHECK(b.submit(lim(3, "a", Side::Buy, 1000, 1)).reason == "duplicate order id");
}

static std::string run(Engine& e, const std::string& cmd) {
    std::ostringstream out;
    e.handle(cmd, out);
    return out.str();
}

static void test_protocol() {
    Engine e;
    std::string a = run(e, "N 1 OFFA S L 1000 5 alice");
    CHECK(a.find("\"status\":\"resting\"") != std::string::npos);
    CHECK(a.find("\"t\":\"done\"") != std::string::npos);
    std::string b = run(e, "N 2 OFFA B L 1000 5 bob");
    CHECK(b.find("\"t\":\"trade\"") != std::string::npos);
    CHECK(b.find("\"buyer\":\"bob\",\"seller\":\"alice\"") != std::string::npos);
    CHECK(run(e, "N 3 offa B L 1 1 x").find("bad symbol") != std::string::npos);
    CHECK(run(e, "N 4 OFFA B Z 1 1 x").find("bad order type") != std::string::npos);
    CHECK(run(e, "N garbage").find("malformed") != std::string::npos);
    CHECK(run(e, "C 1").find("\"ok\":false") != std::string::npos);  // already filled
    run(e, "N 5 OFFA B L 990 7 carol");
    CHECK(run(e, "D OFFA 5").find("[990,7,1]") != std::string::npos);
    CHECK(run(e, "C 5").find("\"ok\":true") != std::string::npos);
    CHECK(run(e, "T").find("\"trades\":1") != std::string::npos);
    CHECK(run(e, "HELLO").find("unknown command") != std::string::npos);
    std::ostringstream q;
    CHECK(!e.handle("Q", q));
}

int main() {
    test_resting_and_spread();
    test_price_time_priority();
    test_trade_at_resting_price();
    test_partial_then_rest();
    test_market_and_ioc_never_rest();
    test_fill_or_kill();
    test_cancel();
    test_self_trade_prevention();
    test_rejections();
    test_protocol();
    std::printf("engine tests: %d checks, %d failures\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
