// Command assetshash prints the hash of the app integration files built
// into the companion (connect.AssetsHash), for release manifests.
package main

import (
	"fmt"

	"github.com/isycat/dittoSPACE/companion/internal/connect"
)

func main() { fmt.Println(connect.AssetsHash(connect.Assets())) }
