#pragma once

#include <cstdlib>

extern "C" void kmp_set_defaults(char const *defaults);

inline void configure_android_openmp() {
  // KMP_AFFINITY=disabled makes libomp fall back to a topology built from __kmp_xproc while
  // __kmp_avail_proc excludes offline cores, so any hotplugged-off CPU trips
  // __kmp_create_affinity_none_places' CPU-count assertion (SIGABRT in waifu2x::load).
  // "none" disables binding but keeps the runtime affinity-capable; with the flat topology the
  // topology and masks are both built from the same process mask.
  setenv("KMP_AFFINITY", "none", 1);
  setenv("KMP_TOPOLOGY_METHOD", "flat", 1);
  setenv("OMP_PROC_BIND", "false", 1);
  unsetenv("OMP_PLACES");
  kmp_set_defaults("KMP_AFFINITY=none|KMP_TOPOLOGY_METHOD=flat");
}
