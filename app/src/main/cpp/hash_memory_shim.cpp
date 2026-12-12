#include <cstddef>
#include <cstdint>
#include <cstring>

namespace std {
inline namespace __ndk1 {
// Legacy libc++ entry point referenced by the prebuilt glslang objects in
// the NCNN package. NDK r27 removed it from libc++, so provide a local
// MurmurHash64A implementation. glslang only needs a stable hash within
// its own objects, so exact compatibility with old libc++ is not required.
size_t __hash_memory(const void* data, size_t len) noexcept {
    const uint64_t m = 0xc6a4a7935bd1e995ULL;
    const int r = 47;
    uint64_t h = len * m;
    const uint64_t* blocks = static_cast<const uint64_t*>(data);
    const size_t nBlocks = len / 8;
    for (size_t i = 0; i < nBlocks; ++i) {
        uint64_t k;
        std::memcpy(&k, blocks + i, sizeof(k));
        k *= m;
        k ^= k >> r;
        k *= m;
        h ^= k;
        h *= m;
    }
    const unsigned char* tail = static_cast<const unsigned char*>(data) + nBlocks * 8;
    uint64_t k = 0;
    for (size_t i = len & 7; i-- > 0;) {
        k = (k << 8) | tail[i];
    }
    if (len & 7) {
        h ^= k * m;
    }
    h ^= h >> r;
    h *= m;
    h ^= h >> r;
    return static_cast<size_t>(h);
}
}  // namespace __ndk1
}  // namespace std
