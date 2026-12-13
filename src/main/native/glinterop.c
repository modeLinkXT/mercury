/*
 * Native OpenGL interop helper for Mercury on Apple Silicon macOS:
 *
 * 1. Redirects OpenGL.framework symbol pointers in third-party native mod libraries
 *    (such as Effekseer in AAA Particles) to WineMetalGL's libwmglhost.dylib stubs.
 *    Under WineMetalGL, no Apple CGLContextObj is current on the render thread, so
 *    native dylibs directly linked against macOS OpenGL.framework crash with SIGSEGV
 *    inside Apple's libGL.dylib. Modifying those dylibs on disk is not viable because
 *    mods commonly verify SHA-1 checksums on startup and re-extract over modified files.
 *
 * 2. When compiled with MERCURY_MOD_VERSION, intercepts wmgl_get_proc_address lookup
 *    in WineMetalGL's GLFW/SDL3 glue so glGetString(GL_VERSION) reports
 *    "<major>.<minor> Mercury <version>" (e.g. "4.6 Mercury 0.4.0") across
 *    LWJGL, GLFW/SDL3 proc lookups, crash reports, and native mod libraries.
 */
#include <dlfcn.h>
#include <mach-o/dyld.h>
#include <mach-o/loader.h>
#include <mach-o/nlist.h>
#include <mach/mach.h>
#include <mach/vm_map.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define APPLE_LIBGL_ID "/System/Library/Frameworks/OpenGL.framework/Versions/A/Libraries/libGL.dylib"
#define MAX_PENDING_IMAGES 64
#define GL_VERSION_ENUM 0x1F02u
#define MAX_VERSION_CACHE 8

typedef const unsigned char *(*gl_get_string_fn)(unsigned int);
typedef void *(*wmgl_get_proc_address_fn)(const char *);

struct version_cache_entry {
    char prefix[32];
    char formatted[96];
};

struct named_sym {
    const char *name;
    uintptr_t addr;
};

struct gl_remap {
    uintptr_t apple_addr;
    void *wmgl_addr;
};

struct pending_image {
    const struct mach_header_64 *mh;
    intptr_t slide;
    const char *id_name;
    int gl_ordinal;
};

static pthread_mutex_t interop_mutex = PTHREAD_MUTEX_INITIALIZER;

static const struct mach_header_64 *wmglhost_mh;
static intptr_t wmglhost_slide;
static const struct mach_header_64 *apple_libgl_mh;
static intptr_t apple_libgl_slide;

static int remap_initialized;
static struct named_sym *host_gl_syms;
static size_t host_gl_count;
static struct gl_remap *remaps;
static size_t remap_count;

static struct pending_image pending[MAX_PENDING_IMAGES];
static size_t pending_count;

#if defined(MERCURY_MOD_VERSION)
static pthread_mutex_t version_mutex = PTHREAD_MUTEX_INITIALIZER;
static wmgl_get_proc_address_fn real_wmgl_get_proc_address;
static gl_get_string_fn real_gl_get_string;
static struct version_cache_entry version_cache[MAX_VERSION_CACHE];
static size_t version_cache_count;

static const unsigned char *mercury_glGetString(unsigned int name) {
    gl_get_string_fn real_fn = __atomic_load_n(&real_gl_get_string, __ATOMIC_ACQUIRE);
    if (!real_fn) return NULL;
    const unsigned char *orig = real_fn(name);
    if (name != GL_VERSION_ENUM || !orig) return orig;

    const char *mod_ver = MERCURY_MOD_VERSION;
    if (!mod_ver[0]) return orig;

    const char *s = (const char *)orig;
    size_t plen = 0;
    int dots = 0;
    while (s[plen] && s[plen] != ' ') {
        char c = s[plen];
        if (c == '.') {
            if (++dots == 2) break; // Keep only <major>.<minor> (drop .<release>)
        } else if (c < '0' || c > '9') {
            return orig;
        }
        if (++plen >= sizeof(version_cache[0].prefix)) {
            return orig;
        }
    }
    if (plen < 3 || dots == 0 || s[0] == '.' || s[plen - 1] == '.') {
        return orig;
    }

    pthread_mutex_lock(&version_mutex);
    for (size_t i = 0; i < version_cache_count; i++) {
        if (strlen(version_cache[i].prefix) == plen &&
            memcmp(version_cache[i].prefix, s, plen) == 0) {
            const unsigned char *res = (const unsigned char *)version_cache[i].formatted;
            pthread_mutex_unlock(&version_mutex);
            return res;
        }
    }
    if (version_cache_count < MAX_VERSION_CACHE) {
        struct version_cache_entry *e = &version_cache[version_cache_count];
        memcpy(e->prefix, s, plen);
        e->prefix[plen] = '\0';
        int n = snprintf(e->formatted, sizeof(e->formatted), "%s Mercury %s", e->prefix, mod_ver);
        if (n > 0 && (size_t)n < sizeof(e->formatted)) {
            version_cache_count++;
            const unsigned char *res = (const unsigned char *)e->formatted;
            pthread_mutex_unlock(&version_mutex);
            return res;
        }
    }
    pthread_mutex_unlock(&version_mutex);
    return orig;
}

static void *mercury_get_proc_address(const char *name) {
    wmgl_get_proc_address_fn real_gpa =
        __atomic_load_n(&real_wmgl_get_proc_address, __ATOMIC_ACQUIRE);
    if (!real_gpa) return NULL;
    void *proc = real_gpa(name);
    if (proc && name && strcmp(name, "glGetString") == 0) {
        if (proc != (void *)mercury_glGetString) {
            __atomic_store_n(&real_gl_get_string, (gl_get_string_fn)proc, __ATOMIC_RELEASE);
        }
        return (void *)mercury_glGetString;
    }
    return proc;
}

static void *mercury_dlsym(void *handle, const char *symbol) {
    void *sym = dlsym(handle, symbol);
    if (sym && symbol && strcmp(symbol, "wmgl_get_proc_address") == 0) {
        if (sym != (void *)mercury_get_proc_address) {
            __atomic_store_n(&real_wmgl_get_proc_address,
                             (wmgl_get_proc_address_fn)sym, __ATOMIC_RELEASE);
        }
        return (void *)mercury_get_proc_address;
    }
    return sym;
}
#endif

static int cmp_named_sym(const void *a, const void *b) {
    return strcmp(((const struct named_sym *)a)->name, ((const struct named_sym *)b)->name);
}

static int cmp_remap(const void *a, const void *b) {
    uintptr_t pa = ((const struct gl_remap *)a)->apple_addr;
    uintptr_t pb = ((const struct gl_remap *)b)->apple_addr;
    return (pa > pb) - (pa < pb);
}

static int find_symtab(const struct mach_header_64 *mh, intptr_t slide,
                       const struct symtab_command **out_symtab,
                       const struct dysymtab_command **out_dysymtab,
                       uintptr_t *out_linkedit_base) {
    *out_symtab = NULL;
    if (out_dysymtab) *out_dysymtab = NULL;
    *out_linkedit_base = 0;
    if (!mh || mh->magic != MH_MAGIC_64) return 0;

    const uint8_t *cmd_ptr = (const uint8_t *)(mh + 1);
    for (uint32_t i = 0; i < mh->ncmds; i++) {
        const struct load_command *lc = (const struct load_command *)cmd_ptr;
        if (lc->cmd == LC_SYMTAB) {
            *out_symtab = (const struct symtab_command *)lc;
        } else if (lc->cmd == LC_DYSYMTAB && out_dysymtab) {
            *out_dysymtab = (const struct dysymtab_command *)lc;
        } else if (lc->cmd == LC_SEGMENT_64) {
            const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
            if (strncmp(seg->segname, "__LINKEDIT", 16) == 0) {
                *out_linkedit_base = (uintptr_t)(seg->vmaddr + slide - seg->fileoff);
            }
        }
        cmd_ptr += lc->cmdsize;
    }
    return *out_symtab != NULL && *out_linkedit_base != 0;
}

static size_t collect_gl_exports(const struct mach_header_64 *mh, intptr_t slide, struct named_sym **out) {
    *out = NULL;
    const struct symtab_command *symtab = NULL;
    uintptr_t linkedit_base = 0;
    if (!find_symtab(mh, slide, &symtab, NULL, &linkedit_base) || symtab->nsyms == 0) {
        return 0;
    }

    const struct nlist_64 *syms = (const struct nlist_64 *)(linkedit_base + symtab->symoff);
    const char *strtab = (const char *)(linkedit_base + symtab->stroff);
    struct named_sym *buf = malloc(symtab->nsyms * sizeof(*buf));
    if (!buf) return 0;

    size_t count = 0;
    for (uint32_t i = 0; i < symtab->nsyms; i++) {
        uint8_t t = syms[i].n_type;
        if ((t & N_STAB) != 0 || (t & N_TYPE) != N_SECT ||
            !(t & N_EXT) || (t & N_PEXT) != 0 ||
            syms[i].n_value == 0 || syms[i].n_un.n_strx + 3 >= symtab->strsize) {
            continue;
        }
        const char *sname = strtab + syms[i].n_un.n_strx;
        if (sname[0] == '_' && sname[1] == 'g' && sname[2] == 'l') {
            buf[count].name = sname;
            buf[count].addr = (uintptr_t)(syms[i].n_value + slide);
            count++;
        }
    }
    *out = buf;
    return count;
}

static void ensure_remap_table_locked(void) {
    if (remap_initialized || !wmglhost_mh || !apple_libgl_mh) return;
    remap_initialized = 1;

    struct named_sym *host_syms = NULL;
    struct named_sym *apple_syms = NULL;
    size_t host_count = collect_gl_exports(wmglhost_mh, wmglhost_slide, &host_syms);
    size_t apple_count = collect_gl_exports(apple_libgl_mh, apple_libgl_slide, &apple_syms);
    if (host_count == 0 || apple_count == 0) {
        free(host_syms);
        free(apple_syms);
        return;
    }

    qsort(host_syms, host_count, sizeof(*host_syms), cmp_named_sym);
    host_gl_syms = host_syms;
    host_gl_count = host_count;

    struct gl_remap *buf = malloc(apple_count * sizeof(*buf));
    size_t count = 0;
    if (buf) {
        for (size_t i = 0; i < apple_count; i++) {
            struct named_sym key = { .name = apple_syms[i].name, .addr = 0 };
            struct named_sym *match = bsearch(&key, host_syms, host_count, sizeof(*host_syms), cmp_named_sym);
            if (match) {
                buf[count].apple_addr = apple_syms[i].addr;
                buf[count].wmgl_addr = (void *)match->addr;
                count++;
            }
        }
        qsort(buf, count, sizeof(*buf), cmp_remap);
        remaps = buf;
        remap_count = count;
    }

    free(apple_syms);
}

static void inspect_dylib_commands(const struct mach_header_64 *mh, const char **out_id,
                                   int *out_gl_ordinal, int *out_links_wmglhost) {
    *out_id = NULL;
    *out_gl_ordinal = 0;
    *out_links_wmglhost = 0;
    int ordinal = 0;
    const uint8_t *cmd_ptr = (const uint8_t *)(mh + 1);
    for (uint32_t i = 0; i < mh->ncmds; i++) {
        const struct load_command *lc = (const struct load_command *)cmd_ptr;
        if (lc->cmd == LC_ID_DYLIB) {
            const struct dylib_command *dc = (const struct dylib_command *)lc;
            *out_id = (const char *)lc + dc->dylib.name.offset;
        } else if (lc->cmd == LC_LOAD_DYLIB || lc->cmd == LC_LOAD_WEAK_DYLIB ||
                   lc->cmd == LC_REEXPORT_DYLIB || lc->cmd == LC_LAZY_LOAD_DYLIB ||
                   lc->cmd == LC_LOAD_UPWARD_DYLIB) {
            ordinal++;
            const struct dylib_command *dc = (const struct dylib_command *)lc;
            const char *dep = (const char *)lc + dc->dylib.name.offset;
            if (*out_gl_ordinal == 0 && strstr(dep, "OpenGL.framework/") != NULL) {
                *out_gl_ordinal = ordinal;
            }
            if (!*out_links_wmglhost && strstr(dep, "libwmglhost.dylib") != NULL) {
                *out_links_wmglhost = 1;
            }
        }
        cmd_ptr += lc->cmdsize;
    }
}

static int make_page_writable(uintptr_t page, vm_size_t page_sz) {
    if (vm_protect(mach_task_self(), page, page_sz, FALSE,
                   VM_PROT_READ | VM_PROT_WRITE) == KERN_SUCCESS) {
        return 1;
    }
    return vm_protect(mach_task_self(), page, page_sz, FALSE,
                      VM_PROT_READ | VM_PROT_WRITE | VM_PROT_COPY) == KERN_SUCCESS;
}

static void *lookup_indirect_wmgl_stub(uint32_t slot_index, const struct section_64 *sec,
                                       int gl_ordinal, const struct symtab_command *symtab,
                                       const struct dysymtab_command *dysymtab, uintptr_t linkedit_base) {
    if (!symtab || !dysymtab || !linkedit_base || !host_gl_syms) return NULL;
    uint64_t idx = (uint64_t)sec->reserved1 + slot_index;
    if (idx >= dysymtab->nindirectsyms) return NULL;

    const uint32_t *indirect = (const uint32_t *)(linkedit_base + dysymtab->indirectsymoff);
    uint32_t sym_idx = indirect[idx];
    if ((sym_idx & (INDIRECT_SYMBOL_LOCAL | INDIRECT_SYMBOL_ABS)) != 0 || sym_idx >= symtab->nsyms) {
        return NULL;
    }

    const struct nlist_64 *sym = &((const struct nlist_64 *)(linkedit_base + symtab->symoff))[sym_idx];
    int ord = GET_LIBRARY_ORDINAL(sym->n_desc);
    if (ord != gl_ordinal && ord != DYNAMIC_LOOKUP_ORDINAL) return NULL;
    if (sym->n_un.n_strx + 3 >= symtab->strsize) return NULL;

    const char *sname = (const char *)(linkedit_base + symtab->stroff) + sym->n_un.n_strx;
    if (sname[0] != '_' || sname[1] != 'g' || sname[2] != 'l') return NULL;

    struct named_sym key = { .name = sname, .addr = 0 };
    struct named_sym *match = bsearch(&key, host_gl_syms, host_gl_count, sizeof(*host_gl_syms), cmp_named_sym);
    return match ? (void *)match->addr : NULL;
}

static size_t patch_section(const struct section_64 *sec, intptr_t slide, int restore_readonly,
                            int gl_ordinal, const struct symtab_command *symtab,
                            const struct dysymtab_command *dysymtab, uintptr_t linkedit_base) {
    size_t patched = 0;
    void **slots = (void **)(uintptr_t)(sec->addr + slide);
    size_t nslots = (size_t)sec->size / sizeof(void *);
    uint32_t sec_type = sec->flags & SECTION_TYPE;
    int is_lazy = (sec_type == S_LAZY_SYMBOL_POINTERS);
    uintptr_t unlocked_page = 0;
    vm_size_t page_sz = vm_page_size;

    for (size_t i = 0; i < nslots; i++) {
        void *replacement = NULL;
        struct gl_remap key = { .apple_addr = (uintptr_t)slots[i], .wmgl_addr = NULL };
        struct gl_remap *found = bsearch(&key, remaps, remap_count, sizeof(*remaps), cmp_remap);
        if (found) {
            replacement = found->wmgl_addr;
        } else if (is_lazy) {
            // Lazy __la_symbol_ptr slots on older non-chained arm64 dylibs still point at
            // local __stub_helper at image-load time; resolve them via LC_DYSYMTAB instead.
            replacement = lookup_indirect_wmgl_stub((uint32_t)i, sec, gl_ordinal,
                                                    symtab, dysymtab, linkedit_base);
        }
        if (!replacement) continue;

        uintptr_t page = ((uintptr_t)&slots[i]) & ~(uintptr_t)(page_sz - 1);
        if (restore_readonly && page != unlocked_page) {
            if (unlocked_page) {
                vm_protect(mach_task_self(), unlocked_page, page_sz, FALSE, VM_PROT_READ);
                unlocked_page = 0;
            }
            if (!make_page_writable(page, page_sz)) {
                continue;
            }
            unlocked_page = page;
        }
        slots[i] = replacement;
        patched++;
    }
    if (unlocked_page) {
        vm_protect(mach_task_self(), unlocked_page, page_sz, FALSE, VM_PROT_READ);
    }
    return patched;
}

static void patch_image_locked(const struct mach_header_64 *mh, intptr_t slide,
                               const char *id_name, int gl_ordinal) {
    if (!remaps || remap_count == 0) return;

    const struct symtab_command *symtab = NULL;
    const struct dysymtab_command *dysymtab = NULL;
    uintptr_t linkedit_base = 0;
    find_symtab(mh, slide, &symtab, &dysymtab, &linkedit_base);

    size_t total = 0;
    const uint8_t *cmd_ptr = (const uint8_t *)(mh + 1);
    for (uint32_t i = 0; i < mh->ncmds; i++) {
        const struct load_command *lc = (const struct load_command *)cmd_ptr;
        if (lc->cmd == LC_SEGMENT_64) {
            const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
            int is_dc = (strncmp(seg->segname, "__DATA_CONST", 16) == 0);
            int is_d  = (strncmp(seg->segname, "__DATA", 16) == 0);
            if (is_dc || is_d) {
                const struct section_64 *secs = (const struct section_64 *)(seg + 1);
                for (uint32_t s = 0; s < seg->nsects; s++) {
                    const char *sn = secs[s].sectname;
                    if (strncmp(sn, "__got", 16) == 0 ||
                        strncmp(sn, "__la_symbol_ptr", 16) == 0 ||
                        strncmp(sn, "__nl_symbol_ptr", 16) == 0) {
                        total += patch_section(&secs[s], slide, is_dc, gl_ordinal,
                                               symtab, dysymtab, linkedit_base);
                    }
                }
            }
        }
        cmd_ptr += lc->cmdsize;
    }

    if (total > 0) {
        const char *label = "native library";
        if (id_name) {
            const char *slash = strrchr(id_name, '/');
            label = slash ? slash + 1 : id_name;
        }
        fprintf(stderr, "[Mercury] Redirected %zu OpenGL.framework symbols in %s to WineMetalGL\n",
                total, label);
    }
}

#if defined(MERCURY_MOD_VERSION)
static int is_indirect_symbol_named(uint32_t slot_index, const struct section_64 *sec,
                                    const struct symtab_command *symtab,
                                    const struct dysymtab_command *dysymtab,
                                    uintptr_t linkedit_base, const char *target_name) {
    if (!symtab || !dysymtab || !linkedit_base) return 0;
    uint64_t idx = (uint64_t)sec->reserved1 + slot_index;
    if (idx >= dysymtab->nindirectsyms) return 0;

    const uint32_t *indirect = (const uint32_t *)(linkedit_base + dysymtab->indirectsymoff);
    uint32_t sym_idx = indirect[idx];
    if ((sym_idx & (INDIRECT_SYMBOL_LOCAL | INDIRECT_SYMBOL_ABS)) != 0 || sym_idx >= symtab->nsyms) {
        return 0;
    }

    const struct nlist_64 *sym = &((const struct nlist_64 *)(linkedit_base + symtab->symoff))[sym_idx];
    if (sym->n_un.n_strx >= symtab->strsize) return 0;

    const char *sname = (const char *)(linkedit_base + symtab->stroff) + sym->n_un.n_strx;
    return strcmp(sname, target_name) == 0;
}

static void patch_glue_dlsym(const struct mach_header_64 *mh, intptr_t slide) {
    const struct symtab_command *symtab = NULL;
    const struct dysymtab_command *dysymtab = NULL;
    uintptr_t linkedit_base = 0;
    find_symtab(mh, slide, &symtab, &dysymtab, &linkedit_base);

    void *target_dlsym = (void *)dlsym;
    vm_size_t page_sz = vm_page_size;

    const uint8_t *cmd_ptr = (const uint8_t *)(mh + 1);
    for (uint32_t i = 0; i < mh->ncmds; i++) {
        const struct load_command *lc = (const struct load_command *)cmd_ptr;
        if (lc->cmd == LC_SEGMENT_64) {
            const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
            int is_dc = (strncmp(seg->segname, "__DATA_CONST", 16) == 0);
            int is_d  = (strncmp(seg->segname, "__DATA", 16) == 0);
            if (is_dc || is_d) {
                const struct section_64 *secs = (const struct section_64 *)(seg + 1);
                for (uint32_t s = 0; s < seg->nsects; s++) {
                    const char *sn = secs[s].sectname;
                    if (strncmp(sn, "__got", 16) != 0 &&
                        strncmp(sn, "__la_symbol_ptr", 16) != 0 &&
                        strncmp(sn, "__nl_symbol_ptr", 16) != 0) {
                        continue;
                    }
                    void **slots = (void **)(uintptr_t)(secs[s].addr + slide);
                    size_t nslots = (size_t)secs[s].size / sizeof(void *);
                    int is_lazy = ((secs[s].flags & SECTION_TYPE) == S_LAZY_SYMBOL_POINTERS);
                    for (size_t j = 0; j < nslots; j++) {
                        int match = (slots[j] == target_dlsym) ||
                                    (is_lazy && is_indirect_symbol_named((uint32_t)j, &secs[s],
                                                                         symtab, dysymtab,
                                                                         linkedit_base, "_dlsym"));
                        if (!match) continue;

                        uintptr_t page = ((uintptr_t)&slots[j]) & ~(uintptr_t)(page_sz - 1);
                        if (is_dc && !make_page_writable(page, page_sz)) {
                            continue;
                        }
                        slots[j] = (void *)mercury_dlsym;
                        if (is_dc) {
                            vm_protect(mach_task_self(), page, page_sz, FALSE, VM_PROT_READ);
                        }
                    }
                }
            }
        }
        cmd_ptr += lc->cmdsize;
    }
}
#endif

static void drain_pending_locked(void) {
    if (!wmglhost_mh || !apple_libgl_mh || pending_count == 0) return;
    ensure_remap_table_locked();
    for (size_t i = 0; i < pending_count; i++) {
        patch_image_locked(pending[i].mh, pending[i].slide, pending[i].id_name, pending[i].gl_ordinal);
    }
    pending_count = 0;
}

static void on_image_added(const struct mach_header *mh32, intptr_t slide) {
    if (!mh32 || mh32->magic != MH_MAGIC_64 || mh32->cputype != CPU_TYPE_ARM64) return;

    const struct mach_header_64 *mh = (const struct mach_header_64 *)mh32;
    const char *id_name = NULL;
    int gl_ordinal = 0;
    int links_wmglhost = 0;
    inspect_dylib_commands(mh, &id_name, &gl_ordinal, &links_wmglhost);

    // Discover Apple's libGL.dylib (which is arm64e in the dyld shared cache) and libwmglhost
    // BEFORE filtering out arm64e target images below.
    if (id_name) {
        if (strcmp(id_name, APPLE_LIBGL_ID) == 0) {
            pthread_mutex_lock(&interop_mutex);
            apple_libgl_mh = mh;
            apple_libgl_slide = slide;
            drain_pending_locked();
            pthread_mutex_unlock(&interop_mutex);
            return;
        }
        if (strstr(id_name, "libwmglhost.dylib") != NULL) {
            pthread_mutex_lock(&interop_mutex);
            wmglhost_mh = mh;
            wmglhost_slide = slide;
            drain_pending_locked();
            pthread_mutex_unlock(&interop_mutex);
            return;
        }
        if (strncmp(id_name, "/System/", 8) == 0 ||
            strncmp(id_name, "/usr/lib/", 9) == 0 ||
            strstr(id_name, "libwinemetalgl.dylib") != NULL ||
            strstr(id_name, "libmercury_glinterop.dylib") != NULL) {
            return;
        }
    }

    // Never rewrite PAC-authenticated pointers in arm64e target binaries.
    if ((mh32->cpusubtype & ~CPU_SUBTYPE_MASK) == CPU_SUBTYPE_ARM64E) return;

#if defined(MERCURY_MOD_VERSION)
    // Intercept wmgl_get_proc_address in WineMetalGL's GLFW/SDL3 glue before its constructor
    // fills wmglhost_procs, so glGetString(GL_VERSION) reports Mercury's version string.
    if (links_wmglhost) {
        patch_glue_dlsym(mh, slide);
    }
#else
    (void)links_wmglhost;
#endif

    if (gl_ordinal == 0) return;

    pthread_mutex_lock(&interop_mutex);
    if (wmglhost_mh && apple_libgl_mh) {
        ensure_remap_table_locked();
        patch_image_locked(mh, slide, id_name, gl_ordinal);
    } else if (pending_count < MAX_PENDING_IMAGES) {
        int duplicate = 0;
        for (size_t i = 0; i < pending_count; i++) {
            if (pending[i].mh == mh) {
                duplicate = 1;
                break;
            }
        }
        if (!duplicate) {
            pending[pending_count].mh = mh;
            pending[pending_count].slide = slide;
            pending[pending_count].id_name = id_name;
            pending[pending_count].gl_ordinal = gl_ordinal;
            pending_count++;
        }
    }
    pthread_mutex_unlock(&interop_mutex);
}

__attribute__((constructor))
static void mercury_glinterop_init(void) {
    const struct mach_header_64 *found_host = NULL;
    intptr_t found_host_slide = 0;
    const struct mach_header_64 *found_gl = NULL;
    intptr_t found_gl_slide = 0;

    uint32_t count = _dyld_image_count();
    for (uint32_t i = 0; i < count; i++) {
        const char *name = _dyld_get_image_name(i);
        const struct mach_header *mh = _dyld_get_image_header(i);
        if (!name || !mh || mh->magic != MH_MAGIC_64) continue;
        if (!found_host && strstr(name, "/libwmglhost.dylib") != NULL) {
            found_host = (const struct mach_header_64 *)mh;
            found_host_slide = _dyld_get_image_vmaddr_slide(i);
        } else if (!found_gl && strcmp(name, APPLE_LIBGL_ID) == 0) {
            found_gl = (const struct mach_header_64 *)mh;
            found_gl_slide = _dyld_get_image_vmaddr_slide(i);
        }
    }

    pthread_mutex_lock(&interop_mutex);
    if (!wmglhost_mh && found_host) {
        wmglhost_mh = found_host;
        wmglhost_slide = found_host_slide;
    }
    if (!apple_libgl_mh && found_gl) {
        apple_libgl_mh = found_gl;
        apple_libgl_slide = found_gl_slide;
    }
    pthread_mutex_unlock(&interop_mutex);

    _dyld_register_func_for_add_image(on_image_added);
}
