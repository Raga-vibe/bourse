// Throughput benchmark: random limit/market/cancel flow straight into the book.
#include <chrono>
#include <cstdio>
#include <random>
#include <vector>

#include "../src/order_book.hpp"

using namespace bourse;

int main(int argc, char** argv) {
    const int n = argc > 1 ? std::atoi(argv[1]) : 2000000;
    std::mt19937_64 rng(42);
    std::uniform_int_distribution<int> px(9900, 10100), qty(1, 100), kind(0, 99);
    OrderBook book("BENCH");
    std::vector<OrderId> live;
    live.reserve(n);
    long long trades = 0;
    const char* traders[] = {"t0", "t1", "t2", "t3", "t4", "t5", "t6", "t7"};

    auto start = std::chrono::steady_clock::now();
    for (int i = 1; i <= n; ++i) {
        int k = kind(rng);
        if (k < 20 && !live.empty()) {
            std::size_t j = rng() % live.size();
            book.cancel(live[j]);
            live[j] = live.back();
            live.pop_back();
            continue;
        }
        Side s = (rng() & 1) ? Side::Buy : Side::Sell;
        OrderType t = k < 90 ? OrderType::Limit : OrderType::Ioc;
        Order o{static_cast<OrderId>(i), traders[rng() % 8], s, t, px(rng), qty(rng),
                static_cast<std::uint64_t>(i)};
        Result r = book.submit(o);
        trades += static_cast<long long>(r.trades.size());
        if (r.remaining > 0 && t == OrderType::Limit) live.push_back(o.id);
    }
    double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
    std::printf("{\"messages\":%d,\"trades\":%lld,\"seconds\":%.3f,\"msgs_per_sec\":%.0f,"
                "\"ns_per_msg\":%.1f,\"resting\":%zu}\n",
                n, trades, secs, n / secs, secs * 1e9 / n, book.resting_orders());
    return 0;
}
