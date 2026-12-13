/* Synthetic records only. Exercise the private walkers used by both password
 * and recovery protectors without adding any public entry points. */
#define _GNU_SOURCE 1
#include "../dislocker/src/encryption/vmkey.c"

enum { DS_SIZE = sizeof(bitlocker_dataset_t), VMK_SIZE = sizeof(datum_vmk_t),
       STRETCH_SIZE = sizeof(datum_stretch_key_t), CCM_SIZE = sizeof(datum_aes_ccm_t) };

static unsigned checks, failures;
#define CHECK(condition) do { \
    ++checks; \
    if (!(condition)) { \
        ++failures; \
        fprintf(stderr, "FAIL %s:%d: %s\n", __func__, __LINE__, #condition); \
    } \
} while (0)

static uint8_t storage[512];
static dis_ctx_t ctx;

static uint8_t *setup(size_t length)
{
    memset(storage, 0, sizeof(storage));
    ctx = (dis_ctx_t){0};
    ctx.metadata = storage;
    ctx.metadata_size = sizeof(storage);
    ctx.dataset = (bitlocker_dataset_t *)(storage + 0x40);
    ctx.dataset->size = ctx.dataset->copy_size = DS_SIZE + length;
    ctx.dataset->header_size = DS_SIZE;
    return (uint8_t *)ctx.dataset + DS_SIZE;
}

static void record(uint8_t *where, uint16_t length, uint16_t entry, uint16_t value)
{
    datum_header_safe_t h = {length, entry, value, 0};
    memcpy(where, &h, sizeof(h));
}

static void protector(uint8_t *where, uint16_t length, uint16_t range)
{
    record(where, length, DATUMS_ENTRY_VMK, DATUMS_VALUE_VMK);
    datum_vmk_t *vmk = (datum_vmk_t *)where;
    memset(&vmk->guid, 0x5a, 16);
    memcpy(vmk->nonce + 10, &range, sizeof(range));
}

static void protector_ranges(void)
{
    uint8_t guid[16], expected[16];
    memset(expected, 0x5a, sizeof(expected));
    uint8_t *p = setup(8 + 2 * VMK_SIZE);
    record(p, 8, 0, DATUMS_VALUE_UNICODE);
    protector(p + 8, VMK_SIZE, 0x2000);
    CHECK(find_vmk_datum_in_range(&ctx, 0x2000, 0x2000) == p + 8);
    const uint16_t ranges[] = {0x7ff, 0x800, 0xfff, 0x1000, 0x1fff, 0x2001};
    for (size_t i = 0; i < sizeof(ranges) / sizeof(*ranges); ++i) {
        int match = ranges[i] >= 0x800 && ranges[i] <= 0xfff;
        protector(p + 8 + VMK_SIZE, VMK_SIZE, ranges[i]);
        memset(guid, 0, sizeof(guid));
        CHECK(dis_get_recovery_key_id(&ctx, guid) == match);
        CHECK(match ? !memcmp(guid, expected, sizeof(guid)) : guid[0] == 0);
    }
    protector(p, VMK_SIZE, 0x800);
    record(p, VMK_SIZE, DATUMS_ENTRY_FVEK, DATUMS_VALUE_VMK);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    record(p, VMK_SIZE, DATUMS_ENTRY_VMK, DATUMS_VALUE_UNICODE);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
}

static void protector_bounds(void)
{
    uint8_t guid[16];
    /* Keep bytes beyond the declared boundary readable. A sanitizer alone
     * cannot detect a walker borrowing the GUID/nonce from those bytes. */
    const uint16_t lengths[] = {0, 7, 8, VMK_SIZE - 1, VMK_SIZE + 1, UINT16_MAX};
    for (size_t i = 0; i < sizeof(lengths) / sizeof(*lengths); ++i) {
        uint8_t *p = setup(VMK_SIZE);
        protector(p, lengths[i], 0x800);
        CHECK(!dis_get_recovery_key_id(&ctx, guid));
        protector(p, lengths[i], 0x2000);
        CHECK(!find_vmk_datum_in_range(&ctx, 0x2000, 0x2000));
    }
    uint8_t *p = setup(VMK_SIZE - 1);
    protector(p, VMK_SIZE, 0x800);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    ctx.metadata_size = (size_t)(p - storage) + VMK_SIZE - 1;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    p = setup(8 + VMK_SIZE);
    protector(p + 8, VMK_SIZE, 0x800);
    record(p, 0, 0, 0);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    record(p, 7, 0, 0);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    record(p, UINT16_MAX, 0, 0);
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
}

static void dataset_edges(void)
{
    uint8_t *p = setup(VMK_SIZE);
    uint8_t guid[16];
    protector(p, VMK_SIZE, 0x800);
    ctx.metadata_size = (size_t)(p - storage) + VMK_SIZE;
    CHECK(dis_get_recovery_key_id(&ctx, guid));
    ctx.dataset->size = UINT32_MAX;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    ctx.dataset->size = DS_SIZE + 7;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    ctx.dataset->size = DS_SIZE - 1;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    ctx.metadata_size = (size_t)(p - storage) - 1;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    ctx.dataset = NULL;
    CHECK(!dis_get_recovery_key_id(&ctx, guid));
    CHECK(!dis_get_recovery_key_id(NULL, guid));
    CHECK(!dis_get_recovery_key_id(&ctx, NULL));
}

static void nested_bounds(void)
{
    const uint16_t length = VMK_SIZE + STRETCH_SIZE + CCM_SIZE + 16;
    uint8_t *p = setup(length);
    uint8_t *salt = p + VMK_SIZE, *ccm = salt + STRETCH_SIZE, *found = NULL;
    protector(p, length, 0x2000);
    record(salt, STRETCH_SIZE, 0, DATUMS_VALUE_STRETCH_KEY);
    record(ccm, CCM_SIZE + 16, 0, DATUMS_VALUE_AES_CCM);
    CHECK(get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found) && found == salt);
    CHECK(get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found) && found == ccm);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_KEY, &found));
    const uint16_t lengths[] = {0, 7, STRETCH_SIZE - 1, UINT16_MAX};
    for (size_t i = 0; i < sizeof(lengths) / sizeof(*lengths); ++i) {
        record(salt, lengths[i], 0, DATUMS_VALUE_STRETCH_KEY);
        CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found));
        CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    }
    record(salt, STRETCH_SIZE, 0, DATUMS_VALUE_STRETCH_KEY);
    record(ccm, CCM_SIZE - 1, 0, DATUMS_VALUE_AES_CCM);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    record(ccm, CCM_SIZE + 16, 0, DATUMS_VALUE_AES_CCM);
    protector(p, length - 1, 0x2000);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    protector(p, length, 0x2000);
    ctx.metadata_size = (size_t)(p - storage) + length - 1;
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    ctx.metadata_size = sizeof(storage);
    protector(p, VMK_SIZE + 7, 0x2000);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found));
    /* A sibling after the declared end must not satisfy a nested lookup. */
    protector(p, VMK_SIZE + STRETCH_SIZE, 0x2000);
    CHECK(get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found) && found == salt);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    protector(p, length, 0x2000);
    record(salt, STRETCH_SIZE, 0, DATUMS_VALUE_UNICODE);
    CHECK(get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found) && found == ccm);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found));
    record(salt, STRETCH_SIZE, 0, UINT16_MAX);
    CHECK(get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found) && found == ccm);
    ctx.dataset->size--;
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_AES_CCM, &found));
    CHECK(found == NULL);
    ctx.dataset->size++;
    record(p, length, DATUMS_ENTRY_VMK, UINT16_MAX);
    CHECK(!get_nested_datumvaluetype(&ctx, p, DATUMS_VALUE_STRETCH_KEY, &found));
}

static void top_level_ccm(void)
{
    uint8_t *p = setup(8 + CCM_SIZE);
    uint8_t *cur = NULL;
    record(p, 8, 0, UINT16_MAX);
    record(p + 8, CCM_SIZE, DATUMS_ENTRY_FVEK, DATUMS_VALUE_AES_CCM);
    CHECK(get_next_datum(&ctx, NULL, &cur) && cur == p);
    CHECK(get_next_datum(&ctx, cur, &cur) && cur == p + 8);
    CHECK(!get_next_datum(&ctx, cur, &cur) && cur == NULL);
    record(p + 8, CCM_SIZE - 1, DATUMS_ENTRY_FVEK, DATUMS_VALUE_AES_CCM);
    CHECK(!get_next_datum(&ctx, p, &cur));
    record(p + 8, CCM_SIZE + 1, DATUMS_ENTRY_FVEK_2, DATUMS_VALUE_AES_CCM);
    CHECK(!get_next_datum(&ctx, p, &cur));
}

int main(void)
{
    protector_ranges();
    protector_bounds();
    dataset_edges();
    nested_bounds();
    top_level_ccm();
    printf("Protector checks: %u passed, %u failed\n", checks - failures, failures);
    return failures != 0;
}
