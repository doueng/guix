//! Small images from cwebp, dwebp and cjpeg, with the pixels libwebp 1.3.2 reads in
//! them: `sha` is the SHA-256 of `dwebp -pam`'s RGBA rows.

pub const Kind = enum { webp, png };

pub const Exact = struct {
    kind: Kind,
    made_by: []const u8,
    w: u32,
    h: u32,
    sha: *const [64]u8,
    b64: []const u8,
};

pub const exact = [_]Exact{
    .{ .kind = .webp, .made_by = "smooth -q 60", .w = 40, .h = 33,
        .sha = "1dc15cd5646ae70a98a66810ce47d03ca56f9e5ab15ae1c1faae201ee550e491",
        .b64 = "UklGRoAAAABXRUJQVlA4IHQAAAAQBQCdASooACEAPq1Em0m/pyKhNVqoA/AViUAWjQHY3wXj2oFctFYChN79xTVmJ78AAP7x9r/p4YX/H/JcAiSj5poKeo2ypnqEjb2eMx6QWhm8fb5Yq/ZtRB3XPlPh8RV1/OImk4ytZBjaJuO05lItC7cAAA==" },
    .{ .kind = .webp, .made_by = "smooth -q 5 -segments 4 -f 80 -sharpness 3", .w = 64, .h = 48,
        .sha = "3bf2714676d8ee871aaf092e0cdf08ade2af69f49cb47da62de23c3e206e5939",
        .b64 = "UklGRnIAAABXRUJQVlA4IGYAAACwBACdASpAADAAP5nG1mG/ua6/rVZoA/YzCWIAwJgYSmN/QtBmaqqI/fJf//xgAP7uh2troKpsLIhG3iVj16OUkwsHLmTNAB2fJQk2ALrwQ637fBazwkjZ0b/dAkJY8XJ1ZDSCwAA=" },
    .{ .kind = .webp, .made_by = "photo -q 20 -nostrong -f 60", .w = 33, .h = 17,
        .sha = "38515cd244e866758d627816c0141ee6d5a6a94edd691897564472ff1d129497",
        .b64 = "UklGRm4AAABXRUJQVlA4IGIAAAByBACdASohABEAPzmawFi+tCajqrgIB9AnCUAQbmr8Bg3nbWFtr1NbbQ70AAD+5kHfPIvy9ISP8kpV896sYDd06tIWbuA/QNAsyUlI+FTawcGwFm40Ts4Shi4itX0oAAAAAA==" },
    .{ .kind = .webp, .made_by = "photo -q 5 -m 6", .w = 48, .h = 30,
        .sha = "6715534e2cf0e1ebd4974497850cbbdefd9680b17301dd722931079a9e332a0f",
        .b64 = "UklGRl4AAABXRUJQVlA4IFIAAADwAwCdASowAB4AP5W0012/rqstMBqqq/AyiWYAnS+9HfYLDy0qCJ3AAP7eVKx4OHxZWT+c/dRdy06DaXW8YruvMJ2/Hf8OrCkfyr0tKO1oAAAA" },
    .{ .kind = .webp, .made_by = "alpha -q 30 -alpha_filter best", .w = 31, .h = 40,
        .sha = "11ab1deb5febf76857b39dad83321e84248d663189f54b140e674ce7e58d4327",
        .b64 = "UklGRuoAAABXRUJQVlA4WAoAAAAQAAAAHgAAJwAAQUxQSG8AAAANH0AgQFH8v2WUJRER9IOjNpIkKao017M0CPq9KFrLobV0Gk/TrMq9EET0fwJeY4y11sOo/8PEJkJ0gYlNhOgCE5sI0QUmNhFH1e7qelbulia+pYZHuvCeHMdggrNBSwFX6uAJmxRbq+Kqulfl9wAAVlA4IFQAAACQAwCdASofACgAPxF6sFOsJ6QoKrgMAYAiCWIAsOwN+CSXwGzwAP7utq8i/bbv10UWP9hw5pPWflRbpex7Uh8iQrKhDtinzbv9FoE5rnHhskuAAAA=" },
    .{ .kind = .webp, .made_by = "alpha -q 10 -alpha_method 0 -alpha_filter fast", .w = 31, .h = 40,
        .sha = "c855569e8a2fafc4a1368d30f36e37ee3d0d79e944b63cb289af692c4f429233",
        .b64 = "UklGRlYFAABXRUJQVlA4WAoAAAAQAAAAHgAAJwAAQUxQSNkEAAAAw8bJzM/S1djb3uHk5+rt8O3q5+Th3tvY1dLPzMnGw8bJzM/S1djb3uHk5+rt8PPw7ern5OHe29jV0s/MycbJzM/S1djb3uHk5+rt8PP28/Dt6ufk4d7b2NXSz8zJzM/S1djb3uHk5+rt8PP2+fbz8O3q5+Th3tvY1dLPzM/S1djb3uHk5+rt8PP2+fz59vPw7ern5OHe29jV0s/S1djb3uHk5+rt8PP2+fz//Pn28/Dt6ufk4d7b2NXS1djb3uHk5+rt8PP2+fz////8+fbz8O3q5+Th3tvY1djb3uHk5+rt8PP2+fz///////z59vPw7ern5OHe29jb3uHk5+rt8PP2+fz//////////Pn28/Dt6ufk4d7b3uHk5+rt8PP2+fz////////////8+fbz8O3q5+Th3uHk5+rt8PP2+fz///////////////z59vPw7ern5OHk5+rt8PP2+fz//////////////////Pn28/Dt6ufk5+rt8PP2+fz////////////////////8+fbz8O3q5+rt8PP2+fz///////////////////////z59vPw7ert8PP2+fz//////////////////////////Pn28/Dt8PP2+fz////////////////////////////8+fbz8PP2+fz///////////////////////////////z59vP2+fz//////////////////////////////////Pn2+fz////////////////////////////////////8+fz///////////////////////////////////////z//////////////////////////////////////////P///////////////////////////////////////Pn8/////////////////////////////////////Pn2+fz//////////////////////////////////Pn28/b5/P///////////////////////////////Pn28/Dz9vn8/////////////////////////////Pn28/Dt8PP2+fz//////////////////////////Pn28/Dt6u3w8/b5/P///////////////////////Pn28/Dt6ufq7fDz9vn8/////////////////////Pn28/Dt6ufk5+rt8PP2+fz//////////////////Pn28/Dt6ufk4eTn6u3w8/b5/P///////////////Pn28/Dt6ufk4d7h5Ofq7fDz9vn8/////////////Pn28/Dt6ufk4d7b3uHk5+rt8PP2+fz//////////Pn28/Dt6ufk4d7b2Nve4eTn6u3w8/b5/P///////Pn28/Dt6ufk4d7b2NXY297h5Ofq7fDz9vn8/////Pn28/Dt6ufk4d7b2NXS1djb3uHk5+rt8PP2+fz//Pn28/Dt6ufk4d7b2NXSz9LV2Nve4eTn6u3w8/b5/Pn28/Dt6ufk4d7b2NXSz8zP0tXY297h5Ofq7fDz9vn28/Dt6ufk4d7b2NXSz8zJzM/S1djb3uHk5+rt8PP28/Dt6ufk4d7b2NXSz8zJxsnMz9LV2Nve4eTn6u3w8/Dt6ufk4d7b2NXSz8zJxgBWUDggVgAAANADAJ0BKh8AKAA/babJWLs2KSowGqqrYC2JZgCpJ6sEkCj5srOi9AD+6op8+n+RDx2D1adDu1MBA/tnPBTG7t9Hj2VHX7TiChgN/yC8G0wbYeLdmAAA" },
    .{ .kind = .webp, .made_by = "smooth -lossless -m 6", .w = 40, .h = 33,
        .sha = "e3731fac2b70b2ee3cb9386c584c4735d0638292083b35d33297cd0dfcb1d687",
        .b64 = "UklGRkQAAABXRUJQVlA4TDgAAAAvJwAIAAGASNpffYCI/qd4IBZM5u/dF0AMeP8nQPrHoLRtAyYd/x9eXEQgaYu3/YsSEwC51d79AQ==" },
    .{ .kind = .webp, .made_by = "alpha -lossless -exact", .w = 33, .h = 40,
        .sha = "ca48c2d3478b6bc01062a51898958d8d353896c5fc9b540d997fe9c05c67558c",
        .b64 = "UklGRpIAAABXRUJQVlA4TIYAAAAvIMAJEAmASGp/8BEi+p9+ARCE/3IJEf1Pr2DcSJKTA/KPet1g/9MYSNs2lG3/ABJI2ux//1APNpiA5dfbeD3HB/vmB5wGnEQ8hfwEahldEX0JUwHzEcoB2hbqBvqCMxPO/f8DfZLjKc5PcC1zV+S+xFOB5yMrB9a2rG5YX/jMxOcCPht/Ug==" },
    .{ .kind = .webp, .made_by = "two -lossless", .w = 37, .h = 21,
        .sha = "89d6a83baa95bc458472122fc1ab155112dfb7dd4b330104da5aebd33ccb9d06",
        .b64 = "UklGRkgAAABXRUJQVlA4TDwAAAAvJAAFAA/wj/9X/D/5f/7jAWwaSXJ0/jKXWSBDa4kMrQWyUD59ABH9f8ICaGhP5VUaGFWeTgNtyQd/ahE=" },
    .{ .kind = .webp, .made_by = "pal -lossless", .w = 50, .h = 41,
        .sha = "38402b91096ccfc5c54600f90d10e99d00ddffde35ff8a216b07e4f2f920532a",
        .b64 = "UklGRqAAAABXRUJQVlA4TJMAAAAvMQAKAF+gKAAIx4yghPDe3jqI4WYZRbFtUMPaTgtF9LWWQY2/DooiSY0scD6xgAPMIuJ6xUkMREOq5j90a3HarihcJjD7mo6Bh3B9uVxNfICiACAjFVRQQQUVVFBBBRVUUEG+3b+9Ivqvtm0bRrtb8gVRVYRIpqoZM6I7QDe9YEc/+L5gRz/4vmBHP/i+4E//SAAA" },
    .{ .kind = .webp, .made_by = "noise -lossless -m 0 -q 0", .w = 9, .h = 7,
        .sha = "9b1bfd1c1e53ba6f269cb7424f027e9161243957b41f0d1b9455d199a8ac35e7",
        .b64 = "UklGRhQBAABXRUJQVlA4TAgBAAAvCIABAPfhNAIARHl3d0mPu5NcmmayW6NRbQiSjsDRWMFhDiZgECFBislmnVoAQDg/cPF+gB9w+Zq2JWRvzWxLbstW3A/YtteM5ma/+Y8MTtBfXc4ljXdbP1qnTKLGtsFsCl0LLoRePLqjpCi/CJpAOMwy3DUA11QPh6NqlcW/nR1QsaIAlpoLgpmIa/MFyu9bTEdXVAJrQvKRYENrW9YRl7bILcRpiY9Tkz1LU5HzdKtgT6LRjGCtzYlwJnmIGJhHGpEr+jl3MeOCgIBhAIBFs8u2bdsuov9BpOVZjV0OT9Cvc4aJW33GMt/tajOyC3ZD19K2hmJSPGorR0OAXsdLUovDx5jvKQA=" },
    .{ .kind = .webp, .made_by = "noise -lossless", .w = 1, .h = 1,
        .sha = "d6e02ecd587f476920f516b4fa930c0a0c1dcc86c63c8ead02c9b560cd9d3461",
        .b64 = "UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAdQ0Bo1vv+BiOh/AAA=" },
    .{ .kind = .webp, .made_by = "photo -q 92", .w = 30, .h = 21,
        .sha = "8a12bc89ce9b73f355d519bdf0722a12d7cb84a069e3594a1e837b36d9f45031",
        .b64 = "UklGRnoBAABXRUJQVlA4IG4BAAAwCACdASoeABUAPikQhkIhoQwGAgAMAUJZgCdMoR5n7N+KvDgQoGCCtBlgaQKaF4u3swcJXoL8OfBDzPHfh2Y4emVHErqTPTmriAD+/wxb4lIWAGZ6U+QM8ueh4fIC2iXwrPeoC4x7+JWqDDv7XHi3NhJEQlft2sbhix60EipR/swGqjOuHKuzMGGJlHQC7VNOWd6kIZ//ypAsjC2nflZyE//DW9v8fTvpfJZWnE3D+k7ydGbEF6ikJrSUdB+BcUd2afcccOkHXDIwLiX4m7f5SW0m0nT9K/ZTS2rWomndqbqVADKvDJT/AwDpIKUAAMZZfl+OBt0bQygNAHQ4aXOC31GX43FYjVvRNQcIQgGMLrppzGsjuxN3kiPUJeEkwr+t6Tzkf2+Qc+J9cfA8AD2QhGjeSkoSCCp0o2LUl54J9K+NBSOrf42hVZFEFudlM3ALnp3y+JAzIo/1BmZUl+mAjUDtmyZb5PynI9AAAAA=" },
    .{ .kind = .webp, .made_by = "photo -q 75 -sns 100 -segments 4 -strong -f 40", .w = 20, .h = 18,
        .sha = "aa744a28a00d64ced8fa5c34fd9acc151f5417dab15b70694d178e012cd65a87",
        .b64 = "UklGRqIAAABXRUJQVlA4IJYAAABQBACdASoUABIAPrFOnUekoqGUBABICwUlefRhZl/gQO6vYOWsX8Yl8tEAAP7tIG+jAN9CaI5QMYA9rSsIuO1BB8i+Z/1LFs8wFOw3t4pe5uoROfD5vcfFKSIXn/kHjQOu3GtiGb5RCqlRzPezSYxMGBjO767DdYJigpeP/80ZI95HWInhrgFgnLwo8d7aeOA+kbQAAAA=" },
    .{ .kind = .webp, .made_by = "noise -q 40", .w = 24, .h = 17,
        .sha = "c325711da5c5765e684e37771c002241141a15d6e598de8799e0ae0bae352495",
        .b64 = "UklGRnYBAABXRUJQVlA4IGoBAABwCQCdASoYABEAPu1qr1AppaQiqAqpMB2JbACdMoPIOcLH/zo79VdYA/VX2AP2A6y7/Tev+nAUAIY34r3lfoABaXj6diaPZ2KmrWIk/BAF9/gzOMAA/ZpQeFvRZgRS/VTanczcc4uFKedSboGDIAye0luwX8/3krqsKTaFns9fdEcKIIIzlGsZNGQakNNCvUSR+Nx+NqXMsyK06upCpd2Z/6RlJy5cbQFFJGAJLVelAPdJ3peIwAY/rqufPC83esjnvPnEMNDH+zMjsbnjxfq9vkpuQ8ylnfzDg7NZ7/wzcvL8ko0y2Uc/9hicmWfD0owM6MsJao7f4fllJp4SjXXz7LvKMzHFFpJwkhUh3zJ0sKUr0AOJ8QSTRUX8xF7vpFhGqkgz4q0f1l/+g98l4nThS7VKAzouIfrJatUZiH9vBX/jmCQ2nvMniuJrzknqYfm6con/0EXee/80e9u4f7wPloLAKtTAFWGAAA==" },
    .{ .kind = .png, .made_by = "alpha dwebp", .w = 33, .h = 40,
        .sha = "ca48c2d3478b6bc01062a51898958d8d353896c5fc9b540d997fe9c05c67558c",
        .b64 = "iVBORw0KGgoAAAANSUhEUgAAACEAAAAoCAYAAABw65OnAAAA2ElEQVRYhe3WTQ4CIQyG4c+g9/ZoXqzJbByDDKW/YGJ4k27IUJ7l3IDn6wGU4FBk7igoQHhCbcRGzEAgCoki6tyQCKKXC+JFjDJDPAhNJogVYUn9vQXhSXVPi4gk3tcgMhrukRCZsftGiBl193KImV329xAr+nqnRazs816N+EXlRFB9sDjC+0eXqsOVEOIQqyAEATEbQu1wiFmQC0BCZEO6AA0iC8ICtIgoZAiwILwQEWBFWCEqgAehhagBXoQEMQEiCA5iBkQRLcQFyECcEDcgC4GN+CvEAZ9D7VOtbTPcAAAAAElFTkSuQmCC" },
};

/// Lossy, so a decoder may round differently: every pixel (x, y) was drawn as
/// (4x, 4y, 40 + x + y), capped at 255.
pub const Ramp = struct {
    made_by: []const u8,
    w: u32,
    h: u32,
    grey: bool = false,
    b64: []const u8,
};

pub const jpeg_ramps = [_]Ramp{
    .{ .made_by = "cjpeg -quality 75 -optimize -sample 1x1", .w = 40, .h = 33,
        .b64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAhACgDAREAAhEBAxEB/8QAFgABAQEAAAAAAAAAAAAAAAAABAUH/8QAFxABAQEBAAAAAAAAAAAAAAAAAwBhBP/EABgBAQEBAQEAAAAAAAAAAAAAAAQBAgcG/8QAFhEBAQEAAAAAAAAAAAAAAAAAAAMS/9oADAMBAAIRAxEAPwDET58n6ZnQowyzo2dCzDKaOnQowymjp0LPnymjZ0SDDKac8nQswymjp0KMMs6NnQswymjp0KPnymjp0STDKac8nQs+fKaNnQowyzo6dCzDKaOnQowymjZ0STDKac8nQo+fKaOnQswymjZ0KMMs6OnQswymjp0QDtPAzKOydMs6GzKOh0yzodN//9k=" },
    .{ .made_by = "cjpeg -quality 75 -optimize -progressive", .w = 40, .h = 33,
        .b64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wgARCAAhACgDASIAAhEBAxEB/8QAFwABAQEBAAAAAAAAAAAAAAAAAwAEBv/EABcBAQEBAQAAAAAAAAAAAAAAAAEEAwb/2gAMAwEAAhADEAAAAeIVG1CVVLTtMWZGRc+ZNVUuK1RZgWjn1Wi1qiz/xAAWEAEBAQAAAAAAAAAAAAAAAAABAAL/2gAIAQEAAQUCMwQQRmCCCCMwRmCCCCMwQQRERF//xAAXEQEBAQEAAAAAAAAAAAAAAAAAAgMB/9oACAEDAQE/Ac7Z2m2ds7ctmzcf/8QAFhEBAQEAAAAAAAAAAAAAAAAAEQAg/9oACAECAQE/AWZmZx//xAAUEAEAAAAAAAAAAAAAAAAAAABA/9oACAEBAAY/Ak//xAAUEAEAAAAAAAAAAAAAAAAAAABA/9oACAEBAAE/IUioqiKoqD//2gAMAwEAAgADAAAAECtz70vgvw//xAAXEQADAQAAAAAAAAAAAAAAAAAAECEx/9oACAEDAQE/EEsWs2ZP/8QAFhEBAQEAAAAAAAAAAAAAAAAAAQAQ/9oACAECAQE/EGubXNnP/8QAFhABAQEAAAAAAAAAAAAAAAAAYQAg/9oACAEBAAE/EAhhhghhhhghghhhhghhh0D/2Q==" },
    .{ .made_by = "cjpeg -quality 60 -optimize -restart 1 -sample 1x1", .w = 33, .h = 40,
        .b64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA0JCgsKCA0LCgsODg0PEyAVExISEyccHhcgLikxMC4pLSwzOko+MzZGNywtQFdBRkxOUlNSMj5aYVpQYEpRUk//2wBDAQ4ODhMREyYVFSZPNS01T09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT0//wAARCAAoACEDAREAAhEBAxEB/8QAGAABAAMBAAAAAAAAAAAAAAAAAwIFBgf/xAAXEAADAQAAAAAAAAAAAAAAAAAAAgMT/8QAGgEAAgMBAQAAAAAAAAAAAAAAAQQAAgMFBv/EABcRAQEBAQAAAAAAAAAAAAAAAAACERL/3QAEAAX/2gAMAwEAAhEDEQA/AOdpIZ1WKOkyaZijJMGmYoyTBpmaJkTWvT//0MOkzbSsUdJg0zNGSYNMxR0mDTMUnmTWvT//0cmky2ubFHSQNMxRkmDTM0dJg0zFJ5E1r0//0qBJldcWaMkgaZijJMmmZo6TBpmKTzBrXp//06xJmOvOzRkmTTMUdJg0zFGSYNMzRMwa16f/2Q==" },
    .{ .made_by = "cjpeg -grayscale -optimize", .w = 24, .h = 17, .grey = true,
        .b64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAARABgBAREA/8QAFgABAQEAAAAAAAAAAAAAAAAABAIH/8QAFxABAQEBAAAAAAAAAAAAAAAAAwBhBP/aAAgBAQAAPwDET58lGGSzDKTDJZhkowyMco5R3//Z" },
};
