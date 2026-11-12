# Publish as a private GitHub repository

The local Git history is included in `sphinx.bundle` on branch `master`.

1. In GitHub, create `mariuszmarzec/sphinx` with **Private** visibility. Leave it empty: do not initialize it with a README, license, or `.gitignore`.
2. Download `sphinx.bundle` and clone it locally:

   ```bash
   git clone /path/to/sphinx.bundle sphinx
   cd sphinx
   git remote add origin git@github.com:mariuszmarzec/sphinx.git
   git push -u origin master
   ```

For HTTPS, use `https://github.com/mariuszmarzec/sphinx.git` as the remote URL instead.
