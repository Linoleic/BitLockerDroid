/* Emit the native header parser's result for use by the shared fixtures. */
#include <pthread.h>
#include "dislocker/dislocker_priv.h"
#include <inttypes.h>
#include <stdarg.h>
#include <stdio.h>

void host_set_image(const char *path);

void dis_set_error(const char *format, ...)
{
    va_list args;
    va_start(args, format);
    vfprintf(stderr, format, args);
    va_end(args);
    fputc('\n', stderr);
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        fprintf(stderr, "Usage: %s IMAGE\n", argv[0]);
        return 2;
    }

    dis_ctx_t ctx = {0};
    host_set_image(argv[1]);
    if (dis_io_init(&ctx) != 0)
        return 1;

    int result = dis_metadata_read_header(&ctx);
    dis_io_destroy(&ctx);

    switch (result) {
    case DIS_RET_SUCCESS:
        printf("{\"result\":\"ok\",\"sector_size\":%u,\"regions\":[%" PRIu64 ",%" PRIu64 ",%" PRIu64 "]}\n",
            (unsigned)ctx.sector_size, ctx.regions[0], ctx.regions[1], ctx.regions[2]);
        break;
    case DIS_RET_ERROR_VOLUME_HEADER_READ:
        puts("{\"result\":\"header_read\"}");
        break;
    case DIS_RET_ERROR_VOLUME_HEADER_CHECK:
        puts("{\"result\":\"header_check\"}");
        break;
    case DIS_RET_ERROR_METADATA_OFFSET:
        puts("{\"result\":\"metadata_offset\"}");
        break;
    default:
        fprintf(stderr, "Unexpected volume header result: %d\n", result);
        return 1;
    }

    return 0;
}
