package com.aeroportal.client.manager;

/** GUI coordinates, independent of framebuffer pixels and the selected GUI scale. */
record ManagerLayout(int x, int y, int width, int height) {
    static ManagerLayout center(int screenWidth, int screenHeight) {
        int width = Math.min(screenWidth - 12, 596);
        int height = Math.min(screenHeight - 12, 366);
        return new ManagerLayout((screenWidth - width) / 2, (screenHeight - height) / 2, width, height);
    }

    int left() { return x + 8; }
    int right() { return x + width - 8; }
    int top() { return y + 53; }
    int bottom() { return y + height - 24; }
    int listWidth() { return (right() - left()) * 38 / 100; }
    int details() { return left() + listWidth() + 6; }
    int detailWidth() { return right() - details(); }
    int actionStep() { return (detailWidth() + 3) / 3; }
    int filterWidth() { return Math.min(130, (right() - left()) / 3); }
    int searchWidth() { return right() - left() - 64 - filterWidth(); }
    int rowArea() { return bottom() - top() - 22; }
    int pageSize() { return Math.max(1, rowArea() / 30); }
    int row(int index) { return top() + index * rowArea() / pageSize(); }
    int resizedPage(int page, ManagerLayout previous) { return page * previous.pageSize() / pageSize(); }
    int endpointHeight() { return (bottom() - top() - 54) / 2; }
}
