# Link Server 🎄

A Christmas-themed panel for making short links that send people straight into a Roblox game server.

| Page | What it does |
|---|---|
| `/admin` | Enter the **admin key** to create and delete **buyer keys** |
| `/` | Buyers enter their key, type a Place ID (the game's icon appears) and a Job ID, then press **Create** |
| `/<uuid>` | The generated link. It redirects to `https://www.roblox.com/games/start?placeId=…&gameInstanceId=…` instantly, on the server, with nothing shown first |

Deleting a buyer key also deletes all of that buyer's links. Buyers can delete their own links.

## Run it

```bash
cd link-server
npm install
ADMIN_KEY="choose-a-long-secret" npm start
```

Then open http://localhost:3000/admin. Without `ADMIN_KEY`, a random admin key is created on the first run, printed to the console and saved in `data.json`.

## Settings (environment variables)

- `ADMIN_KEY`: the admin key
- `PORT`: the port to listen on (default 3000)
- `DATA_FILE`: where keys and links are saved (default `data.json` next to `server.js`)

## Hosting

The server needs Node 18 or newer, and somewhere to keep `data.json`: Render (with a disk), Railway (with a volume), Fly.io or any VPS.
If the host wipes files on every deploy, all keys and links are lost each time, so give it a persistent disk.
Static hosts such as GitHub Pages or Netlify can't run this, because it needs a server.
