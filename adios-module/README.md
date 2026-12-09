# ADIOS jako moduł do stockowego kernela

ADIOS 4.0.0-rc1 (Masahito Suzuki) zbudowany jako `adios.ko` dla stockowego GKI RMX8899,
ładowany przez moduł APatch/KernelSU (`module/`). Kernel i root zostają bez zmian.

| Kernel | Build GKI | ACK commit |
|---|---|---|
| 6.12.38-android16-5-g8c67d4274c0a-ab14275539-4k (A16 16.0.7) | 14275539 | 8c67d4274c0a58ffc653d970c704dab2a2e435c9 |

Sprawdzone względem stockowego kernela (release `gki-artifacts`):
- wszystkie 54 importowane symbole są w KMI (`abi_symbollist.raw`), CRC zgodne z `vmlinux.symvers`,
- hashe kCFI callbacków takie same jak wbudowanego mq-deadline,
- układ struktur (request, request_queue, bio, blk_mq_hw_ctx, task_struct, blkcg_gq…) zgodny z BTF stockowego Image.

Moduł: po starcie (+20 s) ładuje `ko/$(uname -r).ko` i ustawia `adios` na `sd*`.
Jeśli start z ADIOS nie przetrwa minuty, następny start go wyłącza. Akcja = włącz/wyłącz.
