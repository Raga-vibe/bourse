// bourse-engine: reads commands on stdin, writes JSON events on stdout.
// The Java server owns this process and talks to it over pipes.
#include <iostream>
#include <string>

#include "engine.hpp"

int main() {
    std::ios::sync_with_stdio(false);
    std::cin.tie(nullptr);
    bourse::Engine engine;
    std::string line;
    while (std::getline(std::cin, line)) {
        if (!engine.handle(line, std::cout)) break;
    }
    return 0;
}
