using PersonalServer.App.Views;

namespace PersonalServer.Tests;

public class IconDataTests
{
    [Fact]
    public void EveryIconIsAWellFormedPath()
    {
        Assert.True(IconData.Paths.Count >= 25);
        foreach (var (name, d) in IconData.Paths) Assert.True(IconData.Check(d) is null, $"{name}: {IconData.Check(d)}");
    }

    [Fact]
    public void TheFourKindsHaveTheirOwnIcons()
    {
        var shapes = new[] { "phone", "tablet", "laptop", "desktop" }.Select(k => IconData.Paths[IconData.ForKind(k)]).Distinct().Count();
        Assert.Equal(4, shapes);
        Assert.Equal("phone", IconData.ForKind(null)); Assert.Equal("phone", IconData.ForKind("toaster"));
        Assert.Equal("tablet", IconData.ForKind("tablet")); Assert.Equal("laptop", IconData.ForKind("laptop")); Assert.Equal("desktop", IconData.ForKind("desktop"));
    }

    [Theory]
    [InlineData("M1 2h3", "M 1 2 h 3")]
    [InlineData("c1.1.9 2 2", "c 1.1 0.9 2 2")]
    [InlineData("1.99-.9", "1.99 -0.9")]
    [InlineData("M-.5.5z", "M -0.5 0.5 z")]
    public void CompactNumbersAreSpelledOut(string raw, string expected) => Assert.Equal(expected, IconData.Normalize(raw));

    [Theory]
    [InlineData("", "empty")]
    [InlineData("L1 2", "must start with M")]
    [InlineData("M1 2 3", "numbers")]
    [InlineData("M1 2c1 2 3 4 5z", "numbers")]
    [InlineData("M1 2z3", "takes no numbers")]
    [InlineData("M1 2a1 1 0 0 1 2 2", "unsupported")]
    [InlineData("M1 2l", "0 numbers")]
    public void MistypedPathsAreCaught(string d, string why) => Assert.Contains(why, IconData.Check(d));

    [Fact]
    public void ImplicitRepeatsAreAccepted() => Assert.Null(IconData.Check("M1 2 3 4 5 6zM0 0h1 2 3v4z"));
}
