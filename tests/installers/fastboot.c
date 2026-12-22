/* Atrapa programu fastboot do testow flash_all.sh / flash_all.bat (Linux: gcc, Windows/Wine: mingw).
 * Telefon to folder "phone" obok skryptu: vars (nazwa: wartosc), fail (partycje z bledem zapisu), log, parts/. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static char names[512][96], values[512][96];
static int count;

static void load(void) {
    char line[256];
    FILE *f = fopen("phone/vars", "r");
    if (!f) { fprintf(stderr, "brak phone/vars\n"); exit(9); }
    while (fgets(line, sizeof line, f) && count < 512) {
        char *p = strstr(line, ": ");
        if (!p) continue;
        *p = 0; p += 2; p[strcspn(p, "\r\n")] = 0;
        snprintf(names[count], 96, "%s", line); snprintf(values[count++], 96, "%s", p);
    }
    fclose(f);
}
static const char *get(const char *n) { for (int i = 0; i < count; i++) if (!strcmp(names[i], n)) return values[i]; return NULL; }
static void set(const char *n, const char *v) {
    for (int i = 0; i < count; i++) if (!strcmp(names[i], n)) snprintf(values[i], 96, "%s", v);
    FILE *f = fopen("phone/vars", "w");
    for (int i = 0; i < count; i++) fprintf(f, "%s: %s\n", names[i], values[i]);
    fclose(f);
}
static void note(int argc, char **argv) {
    FILE *f = fopen("phone/log", "a");
    for (int i = 1; i < argc; i++) fprintf(f, "%s%s", i > 1 ? " " : "", argv[i]);
    fputc('\n', f); fclose(f);
}
static int listed(const char *file, const char *n) {
    char line[128]; int r = 0;
    FILE *f = fopen(file, "r");
    if (!f) return 0;
    while (fgets(line, sizeof line, f)) { line[strcspn(line, "\r\n")] = 0; if (!strcmp(line, n)) r = 1; }
    fclose(f); return r;
}
static int failed(const char *m) { fprintf(stderr, "FAILED (remote: '%s')\nfastboot: error: Command failed\n", m); return 1; }
static int flash(const char *part, const char *path) {
    char key[128], out[160]; static char buf[1 << 16]; size_t n;
    snprintf(key, sizeof key, "partition-size:%s", part);
    int user = get("is-userspace") && !strcmp(get("is-userspace"), "yes");
    if (!get(key) && !user && !get("hidden")) return failed("(null)Partition not found");
    if (listed("phone/fail", part)) return failed("Error flashing partition");
    FILE *i = fopen(path, "rb");
    if (!i) { fprintf(stderr, "fastboot: error: cannot load '%s'\n", path); return 1; }
    snprintf(out, sizeof out, "phone/parts/%s", part);
    FILE *o = fopen(out, "wb");
    while ((n = fread(buf, 1, sizeof buf, i)) > 0) fwrite(buf, 1, n, o);
    fclose(i); fclose(o);
    fprintf(stderr, "Writing '%s' OKAY\n", part);
    return 0;
}
int main(int argc, char **argv) {
    int i = 1;
    load();
    if (argc > 1 && !strcmp(argv[1], "getvar")) {
        const char *v = get(argv[2]);
        if (v) fprintf(stderr, "%s: %s\n", argv[2], v);
        else fprintf(stderr, "getvar:%s FAILED (remote: 'GetVar Variable Not found')\n", argv[2]);
        fprintf(stderr, "Finished. Total time: 0.001s\n");
        return 0;
    }
    if (argc > 1 && !strcmp(argv[1], "devices")) { printf("SIM123\tfastboot\n"); return 0; }
    note(argc, argv);
    while (i < argc && !strncmp(argv[i], "--disable-", 10)) i++;
    if (i < argc && !strncmp(argv[i], "--set-active=", 13)) { set("current-slot", argv[i] + 13); return 0; }
    if (i + 2 < argc && !strcmp(argv[i], "flash")) return flash(argv[i + 1], argv[i + 2]);
    if (i < argc && !strcmp(argv[i], "reboot")) { set("is-userspace", i + 1 < argc && !strcmp(argv[i + 1], "fastboot") ? "yes" : "no"); return 0; }
    if (i < argc && !strcmp(argv[i], "-w")) return 0;
    fprintf(stderr, "fastboot: nieznane polecenie\n");
    return 2;
}
